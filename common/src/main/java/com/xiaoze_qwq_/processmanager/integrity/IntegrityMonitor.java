package com.xiaoze_qwq_.processmanager.integrity;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xiaoze_qwq_.processmanager.ProcessManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 通用、配置驱动的文件完整性监控（File Integrity Monitoring）。
 *
 * <p>职责单一：为一个实例维护一组“受保护文件（Protected files）”，通过“模式匹配（Pattern matching）”
 * 决定保护范围，生成并校验“基线（Baseline）”。基线使用 HMAC-SHA256 签名，签名密钥存放在实例工作目录
 * 之外，因此同时篡改受保护文件与基线本身无法通过校验。</p>
 *
 * <p>安全要点：</p>
 * <ul>
 *   <li>失败关闭（Fail-closed）：扫描异常、权限错误、基线损坏、签名不匹配、超时，一律判定为不通过。</li>
 *   <li>路径安全：先规范化（normalize），拒绝绝对路径与 {@code ..} 逃逸，不跟随符号链接，
 *       并校验真实路径仍位于工作目录内；拒绝非普通文件。</li>
 *   <li>配置绑定：基线中记录模式与模式设置（mode/patterns）的哈希快照，配置被篡改也会导致校验失败。</li>
 *   <li>资源限制：限制扫描文件数、单文件大小与总字节数，采用流式哈希，避免资源耗尽。</li>
 * </ul>
 *
 * <p>本类不包含任何具体的业务文件名或后缀；保护范围完全由配置中的模式决定。</p>
 */
public final class IntegrityMonitor {

    /** 基线文件名（实例工作目录内）。 */
    public static final String BASELINE_FILE_NAME = ".pm_integrity.json";
    private static final int BASELINE_FORMAT_VERSION = 1;

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    /**
     * 扫描/校验在独立线程执行，绝不占用主线程。
     * 使用有界线程池（最多 4 个并发扫描，队列有界）：避免大量实例同时启动/刷新时
     * 无限制创建线程造成资源耗尽，超出的任务由调用方的超时门闩保护。
     */
    private static final int SCAN_MAX_THREADS = 4;
    private static final ThreadPoolExecutor SCAN_EXECUTOR = new ThreadPoolExecutor(
            0, SCAN_MAX_THREADS, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "PM-Integrity-Scan");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    // ---- 资源限制（可通过构造参数覆盖，默认取保守值） ----
    private static final int DEFAULT_MAX_FILES = 100_000;
    private static final long DEFAULT_MAX_FILE_BYTES = 512L * 1024L * 1024L;
    private static final long DEFAULT_MAX_TOTAL_BYTES = 8L * 1024L * 1024L * 1024L;
    private static final long DEFAULT_TIMEOUT_SECONDS = 120L;

    private final String instanceId;
    private final Path workDir;
    private final byte[] hmacKey;

    private final int maxFiles;
    private final long maxFileBytes;
    private final long maxTotalBytes;
    private final long timeoutSeconds;

    public IntegrityMonitor(String instanceId, Path workDir, byte[] hmacKey) {
        this(instanceId, workDir, hmacKey,
                DEFAULT_MAX_FILES, DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TOTAL_BYTES, DEFAULT_TIMEOUT_SECONDS);
    }

    public IntegrityMonitor(String instanceId, Path workDir, byte[] hmacKey,
                            int maxFiles, long maxFileBytes, long maxTotalBytes, long timeoutSeconds) {
        this.instanceId = instanceId;
        this.workDir = workDir;
        this.hmacKey = hmacKey;
        this.maxFiles = maxFiles;
        this.maxFileBytes = maxFileBytes;
        this.maxTotalBytes = maxTotalBytes;
        this.timeoutSeconds = timeoutSeconds;
    }

    // ==================== 对外生命周期 ====================

    /**
     * 在实例启动前执行完整性门闩（同步阻塞，直到结果确定）。
     *
     * @param settings 完整性监控配置（mode 与 patterns）
     * @return 校验结果；{@link Result#allowed()} 为 false 时调用方必须拒绝启动。
     */
    public Result verifyOrInitialize(Settings settings) {
        // 在一个独立后台线程完成全部扫描与比对，主线程只等待结果（带超时，超时即失败关闭）。
        Future<Result> future;
        try {
            future = SCAN_EXECUTOR.submit(() -> doVerifyOrInitialize(settings));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 扫描线程池饱和：失败关闭，绝不放行。
            ProcessManager.LOGGER.error("[integrity] instance {} scan rejected (pool saturated); blocking", instanceId);
            return Result.blocked(Reason.ERROR, List.of());
        }
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return Result.blocked(Reason.TIMEOUT, List.of());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return Result.blocked(Reason.ERROR, List.of());
        } catch (ExecutionException e) {
            ProcessManager.LOGGER.error("[integrity] instance {} scan failed", instanceId, e.getCause());
            return Result.blocked(Reason.ERROR, List.of());
        }
    }

    /**
     * 强制重新扫描目录并以当前状态覆盖基线（“信任”操作）。
     *
     * @return 是否成功刷新。
     */
    public boolean refreshBaseline(Settings settings) {
        Future<Boolean> future;
        try {
            future = SCAN_EXECUTOR.submit(() -> {
                try {
                    Baseline baseline = buildBaseline(settings);
                    writeBaseline(baseline);
                    return true;
                } catch (Exception e) {
                    ProcessManager.LOGGER.error("[integrity] instance {} baseline refresh failed", instanceId, e);
                    return false;
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            ProcessManager.LOGGER.error("[integrity] instance {} baseline refresh rejected (pool saturated)", instanceId);
            return false;
        }
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return false;
        } catch (ExecutionException e) {
            ProcessManager.LOGGER.error("[integrity] instance {} baseline refresh failed", instanceId, e.getCause());
            return false;
        }
    }

    // ==================== 核心逻辑 ====================

    private Result doVerifyOrInitialize(Settings settings) {
        if (workDir == null || !Files.isDirectory(workDir)) {
            // 工作目录不存在或不可访问：无法建立信任，失败关闭。
            return Result.blocked(Reason.WORKDIR_UNAVAILABLE, List.of());
        }
        Path baselinePath = workDir.resolve(BASELINE_FILE_NAME);
        try {
            if (!Files.exists(baselinePath, LinkOption.NOFOLLOW_LINKS)) {
                // 首次启动：生成基线并放行。
                Baseline baseline = buildBaseline(settings);
                writeBaseline(baseline);
                ProcessManager.LOGGER.info(
                        "[integrity] instance {} baseline created with {} protected file(s)",
                        instanceId, baseline.files.size());
                return Result.allowed(Reason.INITIALIZED, List.of());
            }

            Baseline stored = readAndVerifyBaseline(baselinePath);
            if (stored == null) {
                // 基线损坏或签名不匹配：失败关闭。
                return Result.blocked(Reason.BASELINE_UNTRUSTED, List.of());
            }

            // 配置快照必须一致，否则视为配置被篡改。
            String currentConfigHash = settingsHash(settings);
            if (!currentConfigHash.equals(stored.settingsHash)) {
                return Result.blocked(Reason.CONFIG_CHANGED, List.of());
            }

            Map<String, String> current = scanProtectedFiles(settings);
            List<Change> changes = diff(stored.files, current);
            if (changes.isEmpty()) {
                return Result.allowed(Reason.UNCHANGED, List.of());
            }
            return Result.blocked(Reason.MODIFIED, changes);
        } catch (SecurityException e) {
            ProcessManager.LOGGER.warn("[integrity] instance {} access denied during scan", instanceId, e);
            return Result.blocked(Reason.ERROR, List.of());
        } catch (Exception e) {
            ProcessManager.LOGGER.error("[integrity] instance {} verification error", instanceId, e);
            return Result.blocked(Reason.ERROR, List.of());
        }
    }

    private Baseline buildBaseline(Settings settings) throws IOException {
        Map<String, String> files = scanProtectedFiles(settings);
        return new Baseline(BASELINE_FORMAT_VERSION, settingsHash(settings), files);
    }

    /** 依据模式过滤并流式哈希所有受保护文件。 */
    private Map<String, String> scanProtectedFiles(Settings settings) throws IOException {
        List<Pattern> patterns = compilePatterns(settings.patterns);
        boolean includeMode = settings.includeMode();
        // 结果按规范化相对路径字典序，便于稳定比较。
        Map<String, String> result = new TreeMap<>();
        long[] totalBytes = {0L};
        int[] fileCount = {0};

        Path rootReal = workDir.toRealPath();
        Files.walkFileTree(workDir, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(workDir)) {
                            // 不跟随符号链接：遇到指向目录的符号链接直接跳过。
                            if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
                            if (!isInsideRoot(rootReal, dir)) return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (!attrs.isRegularFile()) {
                            return FileVisitResult.CONTINUE; // 忽略设备/FIFO 等非普通文件
                        }
                        String rel = toRelativePosix(file);
                        if (rel.isEmpty() || BASELINE_FILE_NAME.equals(rel)) {
                            return FileVisitResult.CONTINUE; // 强制忽略基线自身
                        }
                        if (Files.isSymbolicLink(file)) {
                            return FileVisitResult.CONTINUE; // 忽略符号链接
                        }
                        if (!isInsideRoot(rootReal, file)) {
                            return FileVisitResult.SKIP_SUBTREE; // 越界
                        }
                        if (!matchesAny(patterns, rel, includeMode)) {
                            return FileVisitResult.CONTINUE;
                        }

                        if (++fileCount[0] > maxFiles) {
                            throw new SecurityException("protected file count exceeds limit " + maxFiles);
                        }
                        long size = attrs.size();
                        if (size > maxFileBytes) {
                            throw new SecurityException("file exceeds per-file size limit: " + rel);
                        }
                        totalBytes[0] += size;
                        if (totalBytes[0] > maxTotalBytes) {
                            throw new SecurityException("total scanned bytes exceed limit");
                        }
                        result.put(rel, sha256Hex(file));
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        // 读取失败视为失败关闭信号。
                        throw new SecurityException("failed to access " + file, exc);
                    }
                });
        return result;
    }

    private static boolean matchesAny(List<Pattern> patterns, String relPosix, boolean includeMode) {
        boolean matched = false;
        for (Pattern p : patterns) {
            // Glob 已转换为 PathMatcher 匹配路径字符串；此处使用预编译正则形式。
            if (p.matcher(relPosix).matches()) {
                matched = true;
                break;
            }
        }
        // include 模式：仅当命中白名单才保护；exclude 模式：命中黑名单则不保护。
        return includeMode == matched;
    }

    /**
     * 将配置中的 Glob 模式批量编译为作用在“规范化 POSIX 相对路径”上的正则。
     * 通过 {@code FileSystems.getDefault().getPathMatcher("glob:")} 语义难以跨平台稳定复用，
     * 故这里统一将路径转为 '/' 分隔的相对路径再进行 glob 转换。
     */
    private static List<Pattern> compilePatterns(List<String> globs) {
        List<Pattern> list = new ArrayList<>();
        if (globs == null) return list;
        for (String glob : globs) {
            if (glob == null || glob.isBlank()) continue;
            list.add(Pattern.compile(globToRegex(glob.trim())));
        }
        return list;
    }

    /** 将 glob 转为正则：* 匹配非分隔符片段，** 匹配任意层，? 匹配单字符。 */
    static String globToRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        sb.append('^');
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    // "**/" 或 "**" 均匹配任意层（含零层）
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        sb.append("(?:.*/)?");
                    } else {
                        sb.append(".*");
                    }
                } else {
                    sb.append("[^/]*");
                }
            } else if (c == '?') {
                sb.append("[^/]");
            } else if ("\\.^$|()[]{}+".indexOf(c) >= 0) {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        sb.append('$');
        return sb.toString();
    }

    // ==================== 路径与哈希工具 ====================

    private String toRelativePosix(Path file) {
        Path rel = workDir.relativize(file);
        String s = rel.toString().replace('\\', '/');
        // 规范化：拒绝 . 与 .. 片段（正常遍历不会产生，但防御性处理）。
        if (s.isEmpty() || s.equals(".") || s.startsWith("../") || s.contains("/../") || s.endsWith("/..")) {
            return "";
        }
        return s;
    }

    private static boolean isInsideRoot(Path rootReal, Path candidate) {
        try {
            Path real = candidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
            return real.startsWith(rootReal);
        } catch (IOException e) {
            return false;
        }
    }

    private String sha256Hex(Path file) throws IOException {
        MessageDigest md = messageDigest();
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return toHex(md.digest());
    }

    // ==================== 基线读写与签名 ====================

    private void writeBaseline(Baseline baseline) throws IOException {
        Path target = workDir.resolve(BASELINE_FILE_NAME);
        String body = GSON.toJson(baselineToJson(baseline));
        String signature = sign(body);
        JsonObject root = new JsonObject();
        root.addProperty("signature", signature);
        root.add("payload", JsonParser.parseString(body));
        String content = GSON.toJson(root);

        Path tmp = Files.createTempFile(workDir, BASELINE_FILE_NAME, ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            restrictReadOnly(tmp);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        restrictReadOnly(target);
    }

    private Baseline readAndVerifyBaseline(Path path) throws IOException {
        String content = Files.readString(path, StandardCharsets.UTF_8);
        JsonObject root = JsonParser.parseString(content).getAsJsonObject();
        if (root == null || !root.has("signature") || !root.has("payload")) return null;
        String signature = root.get("signature").getAsString();
        String body = GSON.toJson(root.get("payload"));
        if (!constantTimeEquals(signature, sign(body))) return null;

        JsonObject payload = root.getAsJsonObject("payload");
        int version = payload.has("version") ? payload.get("version").getAsInt() : 0;
        if (version != BASELINE_FORMAT_VERSION) return null;
        String settingsHash = payload.has("settingsHash") ? payload.get("settingsHash").getAsString() : "";
        Map<String, String> files = new TreeMap<>();
        if (payload.has("files")) {
            JsonObject filesObj = payload.getAsJsonObject("files");
            for (Map.Entry<String, JsonElement> e : filesObj.entrySet()) {
                files.put(e.getKey(), e.getValue().getAsString());
            }
        }
        return new Baseline(version, settingsHash, files);
    }

    private JsonObject baselineToJson(Baseline baseline) {
        JsonObject payload = new JsonObject();
        payload.addProperty("version", baseline.version);
        payload.addProperty("settingsHash", baseline.settingsHash);
        payload.addProperty("algorithm", "SHA-256");
        JsonObject files = new JsonObject();
        for (Map.Entry<String, String> e : baseline.files.entrySet()) {
            files.addProperty(e.getKey(), e.getValue());
        }
        payload.add("files", files);
        return payload;
    }

    private static List<Change> diff(Map<String, String> oldFiles, Map<String, String> newFiles) {
        List<Change> changes = new ArrayList<>();
        Set<String> all = new java.util.TreeSet<>();
        all.addAll(oldFiles.keySet());
        all.addAll(newFiles.keySet());
        for (String path : all) {
            String oldHash = oldFiles.get(path);
            String newHash = newFiles.get(path);
            if (oldHash != null && newHash == null) {
                changes.add(new Change(path, ChangeType.DELETED));
            } else if (oldHash == null && newHash != null) {
                changes.add(new Change(path, ChangeType.ADDED));
            } else if (!oldHash.equals(newHash)) {
                changes.add(new Change(path, ChangeType.MODIFIED));
            }
        }
        return changes;
    }

    /** 模式设置的稳定哈希：模式与列表顺序都可能影响保护范围，故全部纳入。 */
    private static String settingsHash(Settings settings) {
        StringBuilder sb = new StringBuilder();
        sb.append(settings.mode).append('\n');
        if (settings.patterns != null) {
            for (String p : settings.patterns) {
                sb.append(p).append('\n');
            }
        }
        return sha256HexOfBytes(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String sign(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
            return toHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    private static MessageDigest messageDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256HexOfBytes(byte[] data) {
        return toHex(messageDigest().digest(data));
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static void restrictReadOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统忽略
        }
    }

    // ==================== 数据模型 ====================

    /** 完整性监控的运行时配置视图。 */
    public record Settings(boolean enabled, String mode, List<String> patterns) {
        public boolean includeMode() {
            return "include".equalsIgnoreCase(mode);
        }

        public boolean valid() {
            return enabled && (includeMode() || "exclude".equalsIgnoreCase(mode));
        }
    }

    public enum Reason { INITIALIZED, UNCHANGED, MODIFIED, BASELINE_UNTRUSTED, CONFIG_CHANGED, WORKDIR_UNAVAILABLE, TIMEOUT, ERROR }

    public enum ChangeType { ADDED, DELETED, MODIFIED }

    public record Change(String path, ChangeType type) {
        @Override
        public String toString() {
            return type + " " + path;
        }
    }

    public record Baseline(int version, String settingsHash, Map<String, String> files) {
    }

    /** 校验结果。allowed() 为 false 时禁止启动。 */
    public static final class Result {
        private final boolean allowed;
        private final Reason reason;
        private final List<Change> changes;

        private Result(boolean allowed, Reason reason, List<Change> changes) {
            this.allowed = allowed;
            this.reason = reason;
            this.changes = List.copyOf(changes);
        }

        static Result allowed(Reason reason, List<Change> changes) {
            return new Result(true, reason, changes);
        }

        static Result blocked(Reason reason, List<Change> changes) {
            return new Result(false, reason, changes);
        }

        public boolean allowed() {
            return allowed;
        }

        public Reason reason() {
            return reason;
        }

        public List<Change> changes() {
            return changes;
        }
    }
}
