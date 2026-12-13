package com.xiaoze_qwq_.processmanager;

import com.xiaoze_qwq_.processmanager.config.Config;
import com.xiaoze_qwq_.processmanager.integrity.IntegrityMonitor;
import com.xiaoze_qwq_.processmanager.monitor.StatusMonitor;
import com.xiaoze_qwq_.processmanager.security.PrivilegeGuard;import com.xiaoze_qwq_.processmanager.network.*;
import com.xiaoze_qwq_.processmanager.util.CommandLineTokenizer;
import com.xiaoze_qwq_.processmanager.util.LogEntry;
import com.xiaoze_qwq_.processmanager.util.RingBuffer;
import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import dev.architectury.networking.NetworkManager;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class ProcessInstance {
    public enum OperationState {
        IDLE,
        STARTING,
        STOPPING,
        RESTARTING,
        FORCE_STOPPING;

        public String getTranslationKey() {
            return "pm.status." + name().toLowerCase();
        }
    }

    private final String instanceId;
    private volatile Config.InstanceConfig config;
    private final Logger LOGGER = ProcessManager.LOGGER;

    private final RingBuffer<LogEntry> outputRing;
    private final Set<ServerPlayer> statusSubscribers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean restartScheduled = new AtomicBoolean(false);
    private final AtomicBoolean manualStopRequested = new AtomicBoolean(false);
    private final AtomicLong currentPid = new AtomicLong(-1);
    private final ReentrantReadWriteLock processLock = new ReentrantReadWriteLock();

    private Process process;
    private BufferedWriter processWriter;
    private OutputStream processRawOutput;
    private InputStream processInputStream;
    private boolean ptyMode = false;
    private ExecutorService outputReaderExecutor;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> pendingRestart;
    private Thread waitForExitThread;
    private StatusMonitor statusMonitor;

    /** 发送停止命令的时刻（毫秒），用于 gracefulStop 模式下判定正常退出 */
    private volatile long gracefulStopSentAt = 0L;


    /** 通过 SSH 接入本实例控制台的订阅者。 */
    public interface ConsoleOutputListener {
        void onConsoleOutput(byte[] data, int length);

        void onConsoleClosed(int exitCode);
    }

    private final Set<ConsoleOutputListener> consoleListeners = ConcurrentHashMap.newKeySet();

    /** 状态界面超过该时长没有请求即视为已关闭，自动退订。 */
    private static final long STATUS_SUBSCRIPTION_TIMEOUT_MS = 15_000L;

    /** 单行原始输出的最大字节数；超过则强制切分，防止超长无换行输出撑爆内存。 */
    private static final int MAX_RAW_LINE_BYTES = 64 * 1024;
    private final Map<UUID, Long> statusRequestTimes = new ConcurrentHashMap<>();

    // 当前操作状态
    private volatile OperationState operationState = OperationState.IDLE;

    public ProcessInstance(String id, Config.InstanceConfig config) {
        this.instanceId = id;
        this.config = config;
        this.outputRing = new RingBuffer<>(config.historyLimit);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PM-" + id + "-Scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    // ==================== 操作状态控制 ====================
    public synchronized boolean startOperation(OperationState newState) {
        if (operationState != OperationState.IDLE) {
            return false;
        }
        operationState = newState;
        return true;
    }

    public void endOperation() {
        operationState = OperationState.IDLE;
    }

    public OperationState getOperationState() {
        return operationState;
    }

    public boolean canStartNewOperation() {
        return operationState == OperationState.IDLE;
    }

    // ==================== 进程启动/停止 ====================
    /** 启动进程；返回是否实际拉起成功（配置缺失或启动异常时返回 false）。 */
    public boolean start() {
        if (!startOperation(OperationState.STARTING)) return false;
        try {
            return startInternal();
        } finally {
            endOperation();
        }
    }

    // ==================== 完整性监控（File Integrity Monitoring） ====================
    /**
     * 启动前的完整性门闩（Startup gate）。返回 false 表示必须拦截本次启动。
     * 失败关闭：任何异常、权限错误、基线不可信或文件变更都阻止启动。
     */
    private boolean runIntegrityGate() {
        Config.IntegrityConfig ic = config.integrity;
        if (ic == null || !ic.enabled) {
            return true; // 未启用则不干预
        }
        Path workDir = resolveWorkingDirectory();
        if (workDir == null) {
            LOGGER.error("[SECURITY] [{}] integrity check blocked: working directory unavailable", instanceId);
            return false;
        }
        byte[] key;
        try {
            key = integrityKey();
        } catch (RuntimeException e) {
            LOGGER.error("[SECURITY] [{}] integrity check blocked: secret key unavailable (fail-closed)", instanceId);
            return false;
        }
        IntegrityMonitor monitor = new IntegrityMonitor(instanceId, workDir, key);
        IntegrityMonitor.Settings settings = new IntegrityMonitor.Settings(
                true, ic.mode, ic.patterns == null ? List.of() : ic.patterns);
        IntegrityMonitor.Result result = monitor.verifyOrInitialize(settings);
        if (result.allowed()) {
            return true;
        }
        logIntegrityFailure(result);
        return false;
    }

    /**
     * 手动刷新基线（供 console 指令调用）。不改变运行状态，仅重建信任。
     */
    public boolean refreshIntegrityBaseline() {
        Config.IntegrityConfig ic = config.integrity;
        Path workDir = resolveWorkingDirectory();
        if (workDir == null) {
            LOGGER.error("[integrity] [{}] baseline refresh failed: working directory unavailable", instanceId);
            return false;
        }
        byte[] key;
        try {
            key = integrityKey();
        } catch (RuntimeException e) {
            LOGGER.error("[integrity] [{}] baseline refresh blocked: secret key unavailable (fail-closed)", instanceId);
            return false;
        }
        IntegrityMonitor monitor = new IntegrityMonitor(instanceId, workDir, key);
        IntegrityMonitor.Settings settings = new IntegrityMonitor.Settings(
                true, ic == null ? "exclude" : ic.mode,
                ic == null || ic.patterns == null ? List.of() : ic.patterns);
        return monitor.refreshBaseline(settings);
    }

    private void logIntegrityFailure(IntegrityMonitor.Result result) {
        StringBuilder sb = new StringBuilder();
        for (IntegrityMonitor.Change c : result.changes()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(c);
        }
        LOGGER.error("[SECURITY] 实例 {} 完整性校验失败！原因={} 变更列表：{}",
                instanceId, result.reason(), sb.length() == 0 ? "(无)" : sb.toString());
    }

    private Path resolveWorkingDirectory() {
        if (config.workingDirectory == null || config.workingDirectory.isEmpty()) {
            return null;
        }
        try {
            return Paths.get(config.workingDirectory).toAbsolutePath().normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /** 派生完整性监控专用的 HMAC 密钥：基于全局机密做域分离，密钥不落在工作目录内。 */
    private static byte[] integrityKey() {
        try {
            byte[] base = Config.getSecretKey();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update("pm-integrity-hmac-v1".getBytes(StandardCharsets.UTF_8));
            md.update(base);
            return md.digest();
        } catch (Exception e) {
            // 失败关闭：机密不可用时不派生弱密钥，交由上层拒绝启动/刷新。
            throw new IllegalStateException("PM secret key unavailable; integrity gate cannot run (fail-closed)", e);
        }
    }

    private boolean startInternal() {
        // 启动门闩（Startup gate）：完整性校验必须在拉起进程之前完成，且失败即拦截。
        // 该调用在获取 processLock 之前执行，避免持有写锁期间进行耗时扫描。
        if (!runIntegrityGate()) {
            return false;
        }
        // 权限门闩（Privilege gate）：高权限（root/管理员）默认拒绝启动；confirm 后尝试降权，失败仍拒绝。
        PrivilegeGuard.Evaluation privilege = PrivilegeGuard.evaluate(
                config.allowElevatedRun, config.privilegedDropUser);
        if (!privilege.allowed()) {
            PrivilegeGuard.logBlocked(instanceId, privilege.reason());
            return false;
        }
        processLock.writeLock().lock();
        try {
            if (running.get()) {
                LOGGER.warn("[{}] process already running", instanceId);
                return false;
            }
            cancelPendingRestart();
            manualStopRequested.set(false);
            killPreviousProcess();
            gracefulStopSentAt = 0L;
            outputRing.clear();

            List<String> command = tokenizeCommand(config.command);
            if (command.isEmpty()) {
                LOGGER.error("[{}] No launch command configured. Set 'command' in the instance config.", instanceId);
                return false;
            }
            // 若确认了高权限运行，则把降权前缀应用到实际启动命令上。
            if (privilege.dropping()) {
                command = PrivilegeGuard.applyToCommand(config.privilegedDropUser, command);
                LOGGER.warn("[SECURITY] [{}] starting managed process under reduced privileges (user '{}')",
                        instanceId, config.privilegedDropUser);
            }

            File workDir = null;
            if (config.workingDirectory != null && !config.workingDirectory.isEmpty()) {
                workDir = new File(config.workingDirectory);
            }

            ptyMode = config.sshEnabled;
            if (ptyMode) {
                process = startPtyProcess(command, workDir);
            } else {
                ProcessBuilder pb = new ProcessBuilder(command);
                if (workDir != null) pb.directory(workDir);
                pb.redirectErrorStream(true);
                config.environment.forEach(pb.environment()::put);
                process = pb.start();
            }
            currentPid.set(process.pid());
            processRawOutput = process.getOutputStream();
            processWriter = new BufferedWriter(new OutputStreamWriter(processRawOutput, StandardCharsets.UTF_8));
            processInputStream = process.getInputStream();
            running.set(true);

            outputReaderExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PM-" + instanceId + "-OutputReader");
                t.setDaemon(true);
                return t;
            });
            outputReaderExecutor.submit(ptyMode ? this::readRawOutputLoop : this::readOutputLoop);

            waitForExitThread = new Thread(() -> {
                try {
                    int exitCode = process.waitFor();
                    LOGGER.info("[{}] process exited with code {}", instanceId, exitCode);
                    running.set(false);
                    handleProcessExit(exitCode);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "PM-" + instanceId + "-WaitForExit");
            waitForExitThread.setDaemon(true);
            waitForExitThread.start();

            statusMonitor = new StatusMonitor(this);
            if (config.enableProcessMonitor || config.enableNetworkMonitor) {
                statusMonitor.start();
            }

            LOGGER.info("[{}] process started: {}", instanceId, maskSensitiveArgs(command));
            return true;
        } catch (IOException e) {
            LOGGER.error("[{}] Failed to start process", instanceId, e);
            running.set(false);
            if (outputReaderExecutor != null) {
                outputReaderExecutor.shutdownNow();
                outputReaderExecutor = null;
            }
            if (processInputStream != null) {
                try { processInputStream.close(); } catch (IOException ignored) {}
                processInputStream = null;
            }
            if (processWriter != null) {
                try { processWriter.close(); } catch (IOException ignored) {}
                processWriter = null;
            }
            return false;
        } finally {
            processLock.writeLock().unlock();
        }
    }

    private Process startPtyProcess(List<String> command, File workDir) throws IOException {
        Map<String, String> env = new HashMap<>(System.getenv());
        env.putAll(config.environment);
        env.putIfAbsent("TERM", "xterm-256color");
        PtyProcessBuilder builder = new PtyProcessBuilder(command.toArray(new String[0]));
        if (workDir != null) builder.setDirectory(workDir.getAbsolutePath());
        builder.setEnvironment(env);
        builder.setRedirectErrorStream(true);
        builder.setInitialColumns(80);
        builder.setInitialRows(24);
        return builder.start();
    }

    private void readOutputLoop() {
        // 仅在获取共享状态引用时加锁，读取完成后立即释放，避免长时间持有锁
        InputStream in;
        processLock.readLock().lock();
        try {
            if (!running.get() || processInputStream == null) return;
            in = processInputStream;
        } finally {
            processLock.readLock().unlock();
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                long now = System.currentTimeMillis();
                String raw = line;
                outputRing.add(new LogEntry(raw, now));
            }
         } catch (IOException e) {
             if (running.get()) LOGGER.error("[{}] Output reader error", instanceId, e);
         }
     }

    private void readRawOutputLoop() {
        InputStream in;
        processLock.readLock().lock();
        try {
            if (!running.get() || processInputStream == null) return;
            in = processInputStream;
        } finally {
            processLock.readLock().unlock();
        }
        byte[] buf = new byte[8192];
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
        try {
            int n;
            while (!Thread.currentThread().isInterrupted() && (n = in.read(buf)) != -1) {
                if (n == 0) continue;
                notifyConsoleOutput(buf, n);
                for (int i = 0; i < n; i++) {
                    byte b = buf[i];
                    if (b == '\n') {
                        emitRawLine(lineBuf.toByteArray());
                        lineBuf.reset();
                    } else {
                        lineBuf.write(b);
                        // 防止被托管进程输出超长无换行行导致内存无限增长（OOM DoS）
                        if (lineBuf.size() >= MAX_RAW_LINE_BYTES) {
                            emitRawLine(lineBuf.toByteArray());
                            lineBuf.reset();
                        }
                    }
                }
            }
            if (lineBuf.size() > 0) emitRawLine(lineBuf.toByteArray());
        } catch (IOException e) {
            if (running.get()) LOGGER.error("[{}] Output reader error", instanceId, e);
        }
    }

    private void emitRawLine(byte[] bytes) {
        if (bytes.length == 0) return;
        int len = bytes.length;
        if (bytes[len - 1] == '\r') len--;
        String raw = new String(bytes, 0, len, StandardCharsets.UTF_8);
        long now = System.currentTimeMillis();
        outputRing.add(new LogEntry(raw, now));
    }

    /**
     * 将启动命令拼接为日志字符串，并对疑似携带敏感信息的参数做脱敏，
     * 避免密码/令牌等通过进程启动日志泄露（如 -Ddb.password=... 或 --token=...）。
     */
    private static String maskSensitiveArgs(List<String> command) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < command.size(); i++) {
            if (i > 0) sb.append(' ');
            String arg = command.get(i);
            String lower = arg.toLowerCase(Locale.ROOT);
            boolean sensitive = lower.contains("password") || lower.contains("passwd")
                    || lower.contains("secret") || lower.contains("token")
                    || lower.contains("apikey") || lower.contains("api_key")
                    || lower.contains("accesskey") || lower.contains("access_key");
            if (!sensitive) {
                sb.append(arg);
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 0) {
                // -Dkey=value、--key=value：只保留键名
                sb.append(arg, 0, eq + 1).append("***");
            } else if (i + 1 < command.size()) {
                // --key value 或单独的 key value：掩码下一个 token
                sb.append(arg).append(" ***");
                i++;
            } else {
                sb.append("***");
            }
        }
        return sb.toString();
    }

    public boolean isSshEnabled() { return config.sshEnabled; }

    public void addConsoleListener(ConsoleOutputListener listener) {
        if (listener != null) consoleListeners.add(listener);
    }

    public void removeConsoleListener(ConsoleOutputListener listener) {
        if (listener != null) consoleListeners.remove(listener);
    }

    private void notifyConsoleOutput(byte[] data, int length) {
        for (ConsoleOutputListener listener : consoleListeners) {
            try {
                listener.onConsoleOutput(data, length);
            } catch (Exception e) {
                LOGGER.warn("[{}] Console listener output error", instanceId, e);
            }
        }
    }

    public void notifyConsoleClosed(int exitCode) {
        for (ConsoleOutputListener listener : consoleListeners) {
            try {
                listener.onConsoleClosed(exitCode);
            } catch (Exception e) {
                LOGGER.warn("[{}] Console listener close error", instanceId, e);
            }
        }
        consoleListeners.clear();
    }

    public boolean writeRawInput(byte[] data) {
        OutputStream out = processRawOutput;
        if (!running.get() || out == null || data == null || data.length == 0) return false;
        try {
            out.write(data);
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public boolean resizeConsole(int columns, int rows) {
        if (columns <= 0 || rows <= 0) return false;
        Process p = process;
        if (!(p instanceof PtyProcess pty)) return false;
        try {
            pty.setWinSize(new WinSize(columns, rows));
            return true;
        } catch (Exception e) {
            LOGGER.warn("[{}] Failed to resize PTY", instanceId, e);
            return false;
        }
    }

    private void killPreviousProcess() {
        long pid = currentPid.get();
        if (pid > 0) {
            ProcessHandle.of(pid).ifPresent(ph -> {
                if (ph.isAlive()) {
                    ph.destroy();
                    try { ph.onExit().get(5, TimeUnit.SECONDS); } catch (Exception e) { ph.destroyForcibly(); }
                }
            });
        }
    }

    private void handleProcessExit(int exitCode) {
        awaitOutputReader();
        notifyConsoleClosed(exitCode);
        Config.InstanceConfig snapshot = config;
        boolean manualStop = manualStopRequested.get();
        boolean normalExit;
        if (manualStop) {
            normalExit = true;
            LOGGER.info("[{}] Manual stop requested, exit code {} is expected.", instanceId, exitCode);
        } else if ("gracefulStop".equalsIgnoreCase(snapshot.exitDetectionMode)) {
            long sentAt = gracefulStopSentAt;
            normalExit = sentAt > 0L
                    && (System.currentTimeMillis() - sentAt) <= snapshot.gracefulStopTimeoutSeconds * 1000L;
            LOGGER.info("[{}] Graceful-stop exit check: normalExit={}", instanceId, normalExit);
        } else {
            normalExit = exitCode == snapshot.exitCode;
        }
        gracefulStopSentAt = 0L;
        cleanupAfterExit();
        if (normalExit) {
            LOGGER.info("[{}] Normal exit detected, not restarting.", instanceId);
            sendInstanceRemovedPacket();
            return;
        }
        if (snapshot.autoRestart) {
            LOGGER.info("[{}] Auto-restarting in 3s...", instanceId);
            scheduleRestart();
        } else {
            sendInstanceRemovedPacket();
        }
    }

    private void awaitOutputReader() {
        ExecutorService reader;
        processLock.readLock().lock();
        try {
            reader = outputReaderExecutor;
        } finally {
            processLock.readLock().unlock();
        }
        if (reader == null) return;
        try {
            reader.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void cleanupAfterExit() {
        processLock.writeLock().lock();
        try {
            if (processInputStream != null) {
                try { processInputStream.close(); } catch (IOException ignored) {}
                processInputStream = null;
            }
            if (outputReaderExecutor != null) {
                outputReaderExecutor.shutdownNow();
                outputReaderExecutor = null;
            }
            if (statusMonitor != null) {
                statusMonitor.stop();
                statusMonitor = null;
            }
            if (processWriter != null) {
                try { processWriter.close(); } catch (IOException ignored) {}
                processWriter = null;
            }
            processRawOutput = null;
            ptyMode = false;
            process = null;
            waitForExitThread = null;
            currentPid.set(-1);
        } finally {
            processLock.writeLock().unlock();
        }
    }

    private void sendInstanceRemovedPacket() {
        ProcessManager.sendToAllPlayers(new InstanceRemovedPacket(instanceId));
    }

    private void scheduleRestart() {
        if (isSchedulerShutdown()) return;
        if (restartScheduled.compareAndSet(false, true)) {
            try {
                pendingRestart = scheduler.schedule(() -> {
                    restartScheduled.set(false);
                    pendingRestart = null;
                    if (!running.get() && !manualStopRequested.get() && !isSchedulerShutdown()) start();
                }, 3, TimeUnit.SECONDS);
            } catch (RejectedExecutionException e) {
                restartScheduled.set(false);
                pendingRestart = null;
                LOGGER.warn("[{}] Scheduler is shut down; auto-restart skipped.", instanceId);
            }
        }
    }

    private void cancelPendingRestart() {
        ScheduledFuture<?> pending = pendingRestart;
        pendingRestart = null;
        restartScheduled.set(false);
        if (pending != null) pending.cancel(false);
    }

    private boolean isSchedulerShutdown() {
        return scheduler.isShutdown();
    }

    public void stop(boolean sendExit) {
        if (!startOperation(sendExit ? OperationState.STOPPING : OperationState.FORCE_STOPPING)) return;
        try {
            stopInternal(sendExit, true);
        } finally {
            endOperation();
        }
    }

    /**
     * 停止进程。锁只保护状态切换与流引用，等待进程退出在锁外完成，
     * 避免长时间持锁阻塞输出读取线程导致管道写满。
     */
    private void stopInternal(boolean sendExit, boolean broadcastRemoved) {
        Process target;
        BufferedWriter writer;
        InputStream input;
        ExecutorService reader;
        Thread waitThread;
        String stopCommand;
        boolean stopCommandSent = false;
        processLock.writeLock().lock();
        try {
            if (!running.get() && process == null) return;
            running.set(false);
            manualStopRequested.set(true);
            cancelPendingRestart();
            target = process;
            writer = processWriter;
            input = processInputStream;
            reader = outputReaderExecutor;
            waitThread = waitForExitThread;
            stopCommand = config.stopCommand;
            if (sendExit && writer != null && target != null && target.isAlive()
                    && stopCommand != null && !stopCommand.isBlank()) {
                gracefulStopSentAt = System.currentTimeMillis();
                try {
                    writer.write(stopCommand);
                    writer.newLine();
                    writer.flush();
                    stopCommandSent = true;
                } catch (IOException e) {
                    LOGGER.warn("[{}] Failed to send stop command", instanceId, e);
                }
            }
        } finally {
            processLock.writeLock().unlock();
        }

        if (target != null) {
            try {
                if (!stopCommandSent) target.destroy();
                if (!target.waitFor(5, TimeUnit.SECONDS) && target.isAlive()) {
                    target.destroy();
                    if (!target.waitFor(2, TimeUnit.SECONDS) && target.isAlive()) {
                        target.destroyForcibly();
                        target.waitFor(5, TimeUnit.SECONDS);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        if (input != null) {
            try { input.close(); } catch (IOException ignored) {}
        }
        if (reader != null) {
            reader.shutdownNow();
            try { reader.awaitTermination(1, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
        if (waitThread != null) waitThread.interrupt();
        if (writer != null) {
            try { writer.close(); } catch (IOException ignored) {}
        }

        processLock.writeLock().lock();
        try {
            if (processInputStream == input) processInputStream = null;
            if (outputReaderExecutor == reader) outputReaderExecutor = null;
            if (waitForExitThread == waitThread) waitForExitThread = null;
            if (processWriter == writer) processWriter = null;
            processRawOutput = null;
            ptyMode = false;
            if (process == target) process = null;
            statusSubscribers.clear();
            statusRequestTimes.clear();
            currentPid.set(-1);
        } finally {
            processLock.writeLock().unlock();
        }
        StatusMonitor monitor = statusMonitor;
        if (monitor != null) monitor.stop();
        if (broadcastRemoved) sendInstanceRemovedPacket();
    }

    public void restart() {
        if (!startOperation(OperationState.RESTARTING)) return;
        CompletableFuture.runAsync(() -> {
            try {
                LOGGER.info("[{}] Restarting instance...", instanceId);
                stopInternal(true, false);
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                startInternal();
                LOGGER.info("[{}] Restart sequence completed for instance", instanceId);
            } finally {
                endOperation();
            }
        }, scheduler);
    }

    public void forceStop() {
        stop(false);
    }

    // ==================== 状态订阅 ====================
    /** 状态订阅：记录最后一次请求时间，超时无请求会被自动移除。 */
    public void addStatusSubscriber(ServerPlayer player) {
        statusRequestTimes.put(player.getUUID(), System.currentTimeMillis());
        statusSubscribers.add(player);
    }

    public void removeStatusSubscriber(ServerPlayer player) {
        statusRequestTimes.remove(player.getUUID());
        statusSubscribers.remove(player);
    }

    public void broadcastStatus() {
        long now = System.currentTimeMillis();
        if (statusSubscribers.isEmpty()) return;
        StatusDataPacket pkt = buildStatusPacket();
        ProcessManager.executeOnServerThread(() -> {
            for (ServerPlayer player : List.copyOf(statusSubscribers)) {
                Long lastRequest = statusRequestTimes.get(player.getUUID());
                if (player.isRemoved()
                        || lastRequest == null
                        || now - lastRequest > STATUS_SUBSCRIPTION_TIMEOUT_MS) {
                    removeStatusSubscriber(player);
                    continue;
                }
                NetworkManager.sendToPlayer(player, pkt);
            }
        });
    }

    private StatusDataPacket buildStatusPacket() {
        boolean running = isRunning();
        Config.InstanceConfig snapshot = config;
        StatusMonitor monitor = statusMonitor;
        String uptime = monitor != null ? monitor.getUptimeFormatted() : "N/A";
        double cpu = monitor != null ? monitor.getCpuUsage() : -1;
        long mem = monitor != null ? monitor.getMemoryMB() : -1;
        double down = monitor != null ? monitor.getDownloadSpeedKBps() : -1;
        double up = monitor != null ? monitor.getUploadSpeedKBps() : -1;
        long rx = monitor != null ? monitor.getTotalRxMB() : -1;
        long tx = monitor != null ? monitor.getTotalTxMB() : -1;
        return new StatusDataPacket(instanceId, running, uptime, cpu, mem, down, up, rx, tx, snapshot.chartMaxPoints);
    }

    // ==================== 工具方法 ====================
    public boolean isRunning() { return running.get(); }
    public String getId() { return instanceId; }
    public Config.InstanceConfig getConfig() { return config; }
    public List<String> getRecentOutput(int lines) {
        return outputRing.getLast(Math.min(lines, outputRing.size())).stream().map(e -> e.message).toList();
    }
    public Process getProcess() {
        processLock.readLock().lock();
        try {
            return process;
        } finally {
            processLock.readLock().unlock();
        }
    }
    public StatusMonitor getStatusMonitor() {
        processLock.readLock().lock();
        try {
            return statusMonitor;
        } finally {
            processLock.readLock().unlock();
        }
    }
    public long getPid() { return currentPid.get(); }
    public RingBuffer<LogEntry> getOutputRing() { return outputRing; }
    public ScheduledExecutorService getScheduler() { return scheduler; }
    public void removeDisconnectedPlayer(UUID uuid) {
        statusSubscribers.removeIf(p -> p.getUUID().equals(uuid));
        statusRequestTimes.remove(uuid);
    }

    public void resizeBuffer(int newSize) {
        outputRing.resize(newSize);
    }

    /** 关闭实例持有的调度器与输出读线程，供服务器停止或实例移除时调用。 */
    public void shutdown() {
        manualStopRequested.set(true);
        cancelPendingRestart();
        try {
            stopInternal(false, false);
        } catch (Exception e) {
            LOGGER.warn("[{}] Error while stopping instance during shutdown", instanceId, e);
        }
        statusSubscribers.clear();
        statusRequestTimes.clear();
        shutdownExecutor(scheduler);
    }

    private static void shutdownExecutor(ExecutorService executor) {
        if (executor == null) return;
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void updateConfig(Config.InstanceConfig newConfig) {
        processLock.writeLock().lock();
        try {
            this.config = newConfig;
            resizeBuffer(newConfig.historyLimit);
        } finally {
            processLock.writeLock().unlock();
        }
    }

    /**
     * 将启动命令字符串拆分为参数列表，支持单引号与双引号包裹含空格的参数。
     */
    public static List<String> tokenizeCommand(String command) {
        return CommandLineTokenizer.tokenize(command);
    }
}