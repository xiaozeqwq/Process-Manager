package com.xiaoze_qwq_.processmanager.ssh;

import com.xiaoze_qwq_.processmanager.InstanceManager;
import com.xiaoze_qwq_.processmanager.ProcessInstance;
import com.xiaoze_qwq_.processmanager.ProcessManager;
import com.xiaoze_qwq_.processmanager.config.Config;
import com.xiaoze_qwq_.processmanager.crypto.PasswordCipherRegistry;
import com.xiaoze_qwq_.processmanager.ext.ExtensionFolderLoader;
import com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;
import dev.architectury.platform.Platform;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.config.keys.AuthorizedKeysAuthenticator;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.server.shell.ShellFactory;
import org.apache.sshd.common.AttributeRepository;
import org.apache.sshd.common.NamedFactory;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.cipher.BuiltinCiphers;
import org.apache.sshd.common.compression.BuiltinCompressions;
import org.apache.sshd.common.kex.BuiltinDHFactories;
import org.apache.sshd.common.kex.KeyExchangeFactory;
import org.apache.sshd.common.mac.BuiltinMacs;
import org.apache.sshd.common.signature.BuiltinSignatures;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;

import org.apache.sshd.common.cipher.Cipher;
import org.apache.sshd.common.compression.Compression;
import org.apache.sshd.common.mac.Mac;
import org.apache.sshd.common.signature.Signature;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 内嵌 SSH 服务端。仅监听回环地址，外网流量由 {@link ProtocolSniffHandler}
 * 从 Minecraft 端口嗅探后桥接进来。客户端以实例编号或实例名称作为用户名，
 * 认证方式由目标实例配置决定（密码或公钥）；登录后直接接入该实例的控制台。
 * 保留用户名 "menu" 使用独立菜单密码认证，登录后进入 TUI 实例管理菜单。
 * 不提供 shell、命令执行或端口转发。
 */
public final class SshServerHost {
    private static final int MAX_AUTH_REQUESTS = 10;
    private static final Duration AUTH_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(10);
    private static final Object DUMMY_LOCK = new Object();
    private static final AttributeRepository.AttributeKey<String> SESSION_INSTANCE_ID =
            new AttributeRepository.AttributeKey<>();
    /** 菜单会话在会话跟踪表中的“实例 ID”占位值；真实实例 ID 均为纯数字，不会冲突。 */
    public static final String MENU_SESSION_ID = "menu";
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("PM-SSH");
    private static volatile String dummyHash;

    private static SshServerHost instance;

    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();
    private final Map<Session, Long> sessionStarts = new ConcurrentHashMap<>();
    private final Map<Session, String> sessionIps = new ConcurrentHashMap<>();
    private final Map<Session, String> sessionInstances = new ConcurrentHashMap<>();
    private final Map<String, AuthorizedKeysAuthenticator> keyAuthenticators = new ConcurrentHashMap<>();

    private SshServer sshd;
    private int localPort = -1;
    private ScheduledExecutorService sessionReaper;

    private SshServerHost() {
    }

    public static synchronized void start() throws IOException {
        if (instance != null) return;
        if (!Config.isSshServerNeeded()) return;
        SshServerHost host = new SshServerHost();
        try {
            host.doStart();
        } catch (IOException | RuntimeException e) {
            host.doStop();
            throw e;
        }
        instance = host;
    }

    public static synchronized void stop() {
        SshServerHost host = instance;
        instance = null;
        if (host != null) host.doStop();
    }

    public static synchronized int getPort() {
        return instance != null ? instance.localPort : -1;
    }

    public static void disconnectAllSessions() {
        SshServerHost host = current();
        if (host != null) host.doDisconnectAll();
    }

    public static void disconnectInstance(String instanceId) {
        SshServerHost host = current();
        if (host != null) host.doDisconnectInstance(instanceId);
    }

    public static void disconnectDisabledInstances() {
        SshServerHost host = current();
        if (host != null) host.doDisconnectDisabledInstances();
    }

    public static synchronized int getActiveSessionCount(String instanceId) {
        if (instance == null) return 0;
        int count = 0;
        for (String id : instance.sessionInstances.values()) {
            if (id.equals(instanceId)) count++;
        }
        return count;
    }

    private static SshServerHost current() {
        synchronized (SshServerHost.class) {
            return instance;
        }
    }

    private void doStart() throws IOException {
        Path hostKey = Platform.getConfigFolder().resolve("pm_ssh_hostkey_ec.ser");

        // sshd 3.0.0 起 Bouncy Castle 不再被反射加载：显式注册 BC provider，
        // 以启用后量子混合 KEX（mlkem768x25519-sha256 / sntrup761x25519-sha512 等）。
        ensureBouncyCastleRegistered();

        sshd = SshServer.setUpDefaultServer();
        sshd.setHost("127.0.0.1");
        sshd.setPort(0);
        sshd.setKeyPairProvider(createHostKeyProvider(hostKey));
        sshd.setUserAuthFactories(List.of(UserAuthPasswordFactory.INSTANCE, UserAuthPublicKeyFactory.INSTANCE));
        sshd.setPasswordAuthenticator(this::authenticatePassword);
        sshd.setPublickeyAuthenticator(this::authenticatePublicKey);
        sshd.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);
        sshd.setSubsystemFactories(Collections.emptyList());

        ConsoleCommandFactory factory = new ConsoleCommandFactory();
        sshd.setShellFactory(factory);
        sshd.setCommandFactory(factory);

        CoreModuleProperties.SERVER_IDENTIFICATION.set(sshd, "PM_Console");
        CoreModuleProperties.MAX_AUTH_REQUESTS.set(sshd, MAX_AUTH_REQUESTS);
        CoreModuleProperties.AUTH_TIMEOUT.set(sshd, AUTH_TIMEOUT);
        CoreModuleProperties.IDLE_TIMEOUT.set(sshd, IDLE_TIMEOUT);
        sshd.addSessionListener(new AuditSessionListener());

        // 应用扩展文件夹中的 SSH 传输算法自定义
        applyTransportCustomizations();

        sshd.start();
        logEffectiveAlgorithms();

        // 启动会话僵尸清理：防御性移除因网络异常未触发 sessionClosed 的条目
        this.sessionReaper = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PM-SSH-SessionReaper");
            t.setDaemon(true);
            return t;
        });
        this.sessionReaper.scheduleWithFixedDelay(this::reapStaleSessions, 1, 1, TimeUnit.MINUTES);

        for (SocketAddress address : sshd.getBoundAddresses()) {
            if (address instanceof InetSocketAddress) {
                localPort = ((InetSocketAddress) address).getPort();
                break;
            }
        }
        if (localPort <= 0) {
            throw new IOException("Could not determine embedded SSH server port");
        }
        restrictFilePermissions(hostKey);
    }

    /** 收集 ssh-ext 各子文件夹中的自定义器，把自定义算法名合并后写入 sshd 3.0.0 的 factory 列表（自定义项在前），并应用主机密钥规范。 */
    private void applyTransportCustomizations() {
        List<SshTransportCustomizer> customizers = com.xiaoze_qwq_.processmanager.ext.ExtensionFolderLoader.getTransportCustomizers();
        if (customizers.isEmpty()) {
            LOGGER.debug("No transport customizers found; using built-in algorithms");
            return;
        }

        List<String> kex = ExtensionFolderLoader.mergeAlgorithmLists(customizers, SshTransportCustomizer::kexAlgorithms);
        List<String> cipher = ExtensionFolderLoader.mergeAlgorithmLists(customizers, SshTransportCustomizer::cipherAlgorithms);
        List<String> mac = ExtensionFolderLoader.mergeAlgorithmLists(customizers, SshTransportCustomizer::macAlgorithms);
        List<String> compression = ExtensionFolderLoader.mergeAlgorithmLists(customizers, SshTransportCustomizer::compressionAlgorithms);
        List<String> sig = ExtensionFolderLoader.mergeAlgorithmLists(customizers, SshTransportCustomizer::signatureAlgorithms);

        applyKexFactories(kex);
        applyCipherFactories(cipher);
        applyMacFactories(mac);
        applyCompressionFactories(compression);
        applySignatureFactories(sig);

        // 自定义主机密钥（首个非 null 者生效）
        for (SshTransportCustomizer c : customizers) {
            HostKeySpec spec = c.hostKey();
            if (spec != null) {
                applyHostKeySpec(spec);
                break;
            }
        }
    }

    /** 自定义 KEX 算法名置前，未命中内置 factory 的名字会被跳过并告警；空列表保持 sshd 默认。 */
    private void applyKexFactories(List<String> names) {
        if (names.isEmpty()) return;
        List<KeyExchangeFactory> merged = new ArrayList<>();
        for (String name : names) {
            BuiltinDHFactories f = findBuiltin(BuiltinDHFactories.values(), name);
            if (f == null) {
                LOGGER.warn("PM-Ext unknown KEX algorithm '{}' ignored", name);
                continue;
            }
            // BuiltinDHFactories 是 DHFactory，需经 ServerBuilder.DH2KEX 转成真正的 KeyExchangeFactory
            KeyExchangeFactory factory = org.apache.sshd.server.ServerBuilder.DH2KEX.apply(f);
            if (factory == null) {
                LOGGER.warn("PM-Ext KEX algorithm '{}' cannot be converted to KeyExchangeFactory; ignored", name);
                continue;
            }
            merged.add(factory);
            LOGGER.info("PM-Ext applied KEX algorithm: {}", f.getName());
        }
        merged.addAll(sshd.getKeyExchangeFactories());
        sshd.setKeyExchangeFactories(merged);
    }

    private void applyCipherFactories(List<String> names) {
        if (names.isEmpty()) return;
        List<NamedFactory<Cipher>> merged = new ArrayList<>();
        for (String name : names) {
            BuiltinCiphers f = findBuiltin(BuiltinCiphers.values(), name);
            if (f == null) {
                LOGGER.warn("PM-Ext unknown cipher algorithm '{}' ignored", name);
                continue;
            }
            merged.add(f);
            LOGGER.info("PM-Ext applied cipher algorithm: {}", f.getName());
        }
        merged.addAll(sshd.getCipherFactories());
        sshd.setCipherFactories(merged);
    }

    private void applyMacFactories(List<String> names) {
        if (names.isEmpty()) return;
        List<NamedFactory<Mac>> merged = new ArrayList<>();
        for (String name : names) {
            BuiltinMacs f = findBuiltin(BuiltinMacs.values(), name);
            if (f == null) {
                LOGGER.warn("PM-Ext unknown MAC algorithm '{}' ignored", name);
                continue;
            }
            merged.add(f);
            LOGGER.info("PM-Ext applied MAC algorithm: {}", f.getName());
        }
        merged.addAll(sshd.getMacFactories());
        sshd.setMacFactories(merged);
    }

    private void applyCompressionFactories(List<String> names) {
        if (names.isEmpty()) return;
        List<NamedFactory<Compression>> merged = new ArrayList<>();
        for (String name : names) {
            BuiltinCompressions f = findBuiltin(BuiltinCompressions.values(), name);
            if (f == null) {
                LOGGER.warn("PM-Ext unknown compression algorithm '{}' ignored", name);
                continue;
            }
            merged.add(f);
            LOGGER.info("PM-Ext applied compression algorithm: {}", f.getName());
        }
        merged.addAll(sshd.getCompressionFactories());
        sshd.setCompressionFactories(merged);
    }

    private void applySignatureFactories(List<String> names) {
        if (names.isEmpty()) return;
        List<NamedFactory<Signature>> merged = new ArrayList<>();
        for (String name : names) {
            BuiltinSignatures f = findBuiltin(BuiltinSignatures.values(), name);
            if (f == null) {
                LOGGER.warn("PM-Ext unknown signature algorithm '{}' ignored", name);
                continue;
            }
            merged.add(f);
            LOGGER.info("PM-Ext applied signature algorithm: {}", f.getName());
        }
        merged.addAll(sshd.getSignatureFactories());
        sshd.setSignatureFactories(merged);
    }

    private static <T extends NamedResource> T findBuiltin(T[] values, String name) {
        for (T v : values) {
            if (v.getName().equalsIgnoreCase(name)) return v;
        }
        return null;
    }

    private void applyHostKeySpec(HostKeySpec spec) {
        if (spec.algorithm() == null || spec.algorithm().isBlank()) {
            LOGGER.warn("PM-Ext host key spec has blank algorithm; ignored");
            return;
        }
        String algorithm = spec.algorithm().trim();
        if (!algorithm.matches("(?i)EC|RSA|Ed25519")) {
            LOGGER.warn("PM-Ext unsupported host key algorithm '{}'; must be EC, RSA, or Ed25519", algorithm);
            return;
        }
        String fileName = spec.fileName();
        if (fileName == null || fileName.isBlank() || !fileName.contains(algorithm)) {
            LOGGER.warn("PM-Ext host key fileName '{}' must contain algorithm identifier '{}'; ignored", fileName, algorithm);
            return;
        }
        Path keyPath = Platform.getConfigFolder().resolve(fileName);
        SimpleGeneratorHostKeyProvider provider = new SimpleGeneratorHostKeyProvider(keyPath);
        provider.setAlgorithm(algorithm);
        if (spec.keySize() > 0) {
            provider.setKeySize(spec.keySize());
        }
        sshd.setKeyPairProvider(provider);
        LOGGER.info("PM-Ext applied custom host key spec: algorithm={}, size={}, file={}", algorithm, spec.keySize(), fileName);
    }

    /** 显式注册 Bouncy Castle JCE provider（若尚未注册），使 sshd 3.0.0 的后量子 KEX 可用。 */
    private static void ensureBouncyCastleRegistered() {
        try {
            if (java.security.Security.getProvider("BC") != null) return;
            Class<?> bcClass = Class.forName("com.xiaoze_qwq_.processmanager.shadow.bouncycastle.jce.provider.BouncyCastleProvider");
            java.security.Provider provider = (java.security.Provider) bcClass.getDeclaredConstructor().newInstance();
            java.security.Security.addProvider(provider);
            LOGGER.info("Registered Bouncy Castle provider for post-quantum KEX support");
        } catch (Throwable t) {
            LOGGER.warn("Bouncy Castle provider not available; post-quantum KEX will be disabled: {}", t.toString());
        }
    }

    /** 启动后记录实际生效的 KEX 列表，便于核认后量子算法是否可用。 */
    private void logEffectiveAlgorithms() {
        try {
            List<String> kexNames = new ArrayList<>();
            for (KeyExchangeFactory f : sshd.getKeyExchangeFactories()) {
                kexNames.add(f.getName());
            }
            LOGGER.info("PM-SSH effective KEX algorithms: {}", kexNames);
        } catch (Throwable t) {
            LOGGER.debug("Failed to log effective KEX algorithms", t);
        }
    }

    private SimpleGeneratorHostKeyProvider createHostKeyProvider(Path hostKey) {
        SimpleGeneratorHostKeyProvider provider = new SimpleGeneratorHostKeyProvider(hostKey);
        provider.setAlgorithm("EC");
        provider.setKeySize(256);
        return provider;
    }

    private boolean authenticatePassword(String username, String password, ServerSession session) {
        String ip = peerIp(session);
        if (SshGuard.isLocked(ip)) {
            SshAudit.authFail(ip, null, "locked");
            return false;
        }

        // 保留用户名 menu：优先于实例解析，进入独立菜单认证路径
        if (Config.isMenuUsername(username)) {
            return authenticateMenuPassword(password, session);
        }

        Config.InstanceConfig cfg = Config.findSshInstanceWithFallback(username);
        String candidate = password == null ? "" : password;
        boolean passwordMode = cfg != null
                && cfg.sshEnabled
                && Config.SSH_AUTH_PASSWORD.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode));
        if (!passwordMode || cfg.sshPasswordHash == null || cfg.sshPasswordHash.isEmpty()) {
            PasswordCipherRegistry.verify(candidate, dummyHash());
            if (cfg == null) SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, cfg == null ? null : cfg.id,
                    cfg == null ? "unknown_instance" : "auth_mode_mismatch");
            return false;
        }

        if (!SshGuard.acquireBcrypt()) {
            SshAudit.authFail(ip, cfg.id, "auth_busy");
            return false;
        }
        boolean ok;
        try {
            ok = Config.verifyInstanceSshPassword(cfg.id, candidate);
        } finally {
            SshGuard.releaseBcrypt();
        }
        if (!ok) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, cfg.id, "bad_password");
            return false;
        }
        if (!registerSession(session, cfg.id, ip)) {
            SshAudit.authFail(ip, cfg.id, "session_limit");
            return false;
        }
        session.setAttribute(SESSION_INSTANCE_ID, cfg.id);
        SshGuard.recordSuccess(ip);
        SshAudit.authOk(ip, cfg.id);
        return true;
    }

    /**
     * 菜单用户名认证：使用独立菜单密码（服务器控制台设置），与实例密码、
     * 主密码完全隔离。菜单未启用时同样消耗哈希以均衡耗时，避免探测。
     */
    private boolean authenticateMenuPassword(String password, ServerSession session) {
        String ip = peerIp(session);
        String candidate = password == null ? "" : password;
        if (!Config.hasMenuPassword()) {
            PasswordCipherRegistry.verify(candidate, dummyHash());
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, MENU_SESSION_ID, "menu_disabled");
            return false;
        }
        if (!SshGuard.acquireBcrypt()) {
            SshAudit.authFail(ip, MENU_SESSION_ID, "auth_busy");
            return false;
        }
        boolean ok;
        try {
            ok = Config.verifyMenuPassword(candidate);
        } finally {
            SshGuard.releaseBcrypt();
        }
        if (!ok) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, MENU_SESSION_ID, "bad_password");
            return false;
        }
        if (!registerSession(session, MENU_SESSION_ID, ip)) {
            SshAudit.authFail(ip, MENU_SESSION_ID, "session_limit");
            return false;
        }
        session.setAttribute(SESSION_INSTANCE_ID, MENU_SESSION_ID);
        SshGuard.recordSuccess(ip);
        SshAudit.authOk(ip, MENU_SESSION_ID);
        return true;
    }

    private boolean authenticatePublicKey(String username, PublicKey key, ServerSession session) {
        String ip = peerIp(session);
        if (SshGuard.isLocked(ip)) {
            SshAudit.authFail(ip, null, "locked");
            return false;
        }

        // 菜单仅支持密码认证，公钥尝试一律拒绝并计入失败
        if (Config.isMenuUsername(username)) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, MENU_SESSION_ID, "menu_password_only");
            closeIfLocked(ip, session);
            return false;
        }

        Config.InstanceConfig cfg = Config.findSshInstance(username);
        boolean publicKeyMode = cfg != null
                && cfg.sshEnabled
                && Config.SSH_AUTH_PUBLICKEY.equals(Config.normalizeSshAuthMode(cfg.sshAuthMode));
        if (!publicKeyMode) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, cfg == null ? null : cfg.id,
                    cfg == null ? "unknown_instance" : "auth_mode_mismatch");
            closeIfLocked(ip, session);
            return false;
        }

        Path keysPath = Config.getSshAuthorizedKeysPath(cfg.id);
        if (!Files.isRegularFile(keysPath)) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, cfg.id, "no_public_keys");
            closeIfLocked(ip, session);
            return false;
        }
        AuthorizedKeysAuthenticator authenticator = keyAuthenticators.computeIfAbsent(
                cfg.id, id -> new AuthorizedKeysAuthenticator(Config.getSshAuthorizedKeysPath(id)));
        if (!authenticator.authenticate(username, key, session)) {
            SshGuard.recordFailure(ip);
            SshAudit.authFail(ip, cfg.id, "bad_public_key");
            closeIfLocked(ip, session);
            return false;
        }
        session.setAttribute(SESSION_INSTANCE_ID, cfg.id);
        return true;
    }

    /** 失败次数达到锁定阈值后立即断开连接，避免继续消耗认证尝试次数。 */
    private static void closeIfLocked(String ip, ServerSession session) {
        if (SshGuard.isLocked(ip)) {
            try {
                session.close(true);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 授权公钥列表变更后失效缓存，使下一次认证重新读取文件。 */
    public static void invalidateKeyCache(String instanceId) {
        SshServerHost host = current();
        if (host == null) return;
        if (instanceId == null || instanceId.isEmpty()) {
            host.keyAuthenticators.clear();
        } else {
            host.keyAuthenticators.remove(instanceId);
        }
    }

    /** 认证成功事件：公钥认证在签名验证完成后才登记会话，避免探测请求提前占位。 */
    private void onAuthenticated(Session session) {
        String instanceId = session.getAttribute(SESSION_INSTANCE_ID);
        if (instanceId == null) return;
        if (sessions.contains(session)) return;
        String ip = peerIp(session);
        if (!(session instanceof ServerSession serverSession)) return;
        if (!registerSession(serverSession, instanceId, ip)) {
            SshAudit.authFail(ip, instanceId, "session_limit");
            try {
                session.close(true);
            } catch (Throwable ignored) {
            }
            return;
        }
        SshGuard.recordSuccess(ip);
        SshAudit.authOk(ip, instanceId);
    }

    private boolean registerSession(ServerSession session, String instanceId, String ip) {
        if (!sessions.add(session)) return true;
        if (!SshGuard.tryAcquireSession(ip)) {
            sessions.remove(session);
            return false;
        }
        sessionStarts.put(session, System.currentTimeMillis());
        sessionIps.put(session, ip);
        sessionInstances.put(session, instanceId);
        return true;
    }

    private void releaseTracking(Session session) {
        if (!sessions.remove(session)) return;
        Long start = sessionStarts.remove(session);
        String ip = sessionIps.remove(session);
        String instanceId = sessionInstances.remove(session);
        SshGuard.releaseSession(ip == null ? peerIp(session) : ip);
        long duration = start == null ? 0L : System.currentTimeMillis() - start;
        SshAudit.sessionClosed(ip == null ? peerIp(session) : ip, instanceId, duration);
    }

    /** 防御性清理：移除超过空闲超时仍未断开的僵尸会话，防止会话 Map 无限残留。 */
    private void reapStaleSessions() {
        long now = System.currentTimeMillis();
        long cutoff = now - IDLE_TIMEOUT.toMillis();
        for (Session session : new ArrayList<>(sessions)) {
            Long start = sessionStarts.get(session);
            if (start != null && start < cutoff) {
                releaseTracking(session);
                try {
                    session.close(true);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void doDisconnectAll() {
        for (Session session : new ArrayList<>(sessions)) {
            releaseTracking(session);
            try {
                session.close(true);
            } catch (Throwable ignored) {
            }
        }
    }

    private void doDisconnectInstance(String instanceId) {
        if (instanceId == null) return;
        for (Session session : new ArrayList<>(sessions)) {
            String currentId = sessionInstances.get(session);
            if (!instanceId.equals(currentId) && !instanceId.equals(session.getAttribute(SESSION_INSTANCE_ID))) {
                continue;
            }
            releaseTracking(session);
            try {
                session.close(true);
            } catch (Throwable ignored) {
            }
        }
    }

    private void doDisconnectDisabledInstances() {
        for (Session session : new ArrayList<>(sessions)) {
            String instanceId = sessionInstances.get(session);
            // 菜单会话不绑定实例，仅由菜单密码清除流程断开
            if (MENU_SESSION_ID.equals(instanceId)) continue;
            Config.InstanceConfig cfg = instanceId == null ? null : Config.getInstanceConfig(instanceId);
            if (cfg != null && cfg.sshEnabled) continue;
            releaseTracking(session);
            try {
                session.close(true);
            } catch (Throwable ignored) {
            }
        }
    }

    private void doStop() {
        SshServer server = sshd;
        sshd = null;
        if (sessionReaper != null) {
            sessionReaper.shutdownNow();
            sessionReaper = null;
        }
        doDisconnectAll();
        if (server != null) {
            try {
                server.stop();
            } catch (Throwable t) {
                ProcessManager.LOGGER.warn("Failed to stop embedded SSH server", t);
            }
        }
    }

    private static String dummyHash() {
        String value = dummyHash;
        if (value != null) return value;
        synchronized (DUMMY_LOCK) {
            if (dummyHash == null) {
                dummyHash = PasswordCipherRegistry.hash("pm-dummy-" + UUID.randomUUID());
            }
            return dummyHash;
        }
    }

    /** 桥接场景下把回环端口映射为真实客户端 IP；包内可见供菜单命令复用。 */
    static String peerIp(Session session) {
        if (session == null) return "unknown";
        try {
            SocketAddress address = session.getRemoteAddress();
            if (address instanceof InetSocketAddress inet) {
                String mapped = SshBridgeRegistry.lookup(inet.getPort());
                if (mapped != null) return mapped;
                if (inet.getAddress() != null) {
                    if (inet.getAddress().isLoopbackAddress()) return "local";
                    return inet.getAddress().getHostAddress();
                }
            }
        } catch (Throwable ignored) {
        }
        return "unknown";
    }

    private static void restrictFilePermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private final class AuditSessionListener implements SessionListener {
        @Override
        public void sessionEvent(Session session, Event event) {
            if (event == Event.KexCompleted) {
                enforceConnectionLimits(session);
            } else if (event == Event.Authenticated) {
                onAuthenticated(session);
            }
        }

        @Override
        public void sessionClosed(Session session) {
            releaseTracking(session);
        }
    }

    /** 在 KEX 完成时限流：此时桥接已注册来源 IP，避免把回环地址当成所有客户端。 */
    private static void enforceConnectionLimits(Session session) {
        String ip = peerIp(session);
        if (SshGuard.isLocked(ip)) {
            SshAudit.authFail(ip, null, "locked");
            closeQuietly(session);
            return;
        }
        if (!SshGuard.allowNewConnection(ip)) {
            SshAudit.authFail(ip, null, "rate_limited");
            closeQuietly(session);
        }
    }

    private static void closeQuietly(Session session) {
        try {
            session.close(true);
        } catch (Throwable ignored) {
        }
    }

    /** 仅允许交互式 shell 请求：menu 用户名进入 TUI 菜单，其余接入实例控制台；exec 一律拒绝。 */
    private static final class ConsoleCommandFactory implements ShellFactory, CommandFactory {
        @Override
        public Command createShell(ChannelSession channel) {
            return createCommand(channel, null);
        }

        @Override
        public Command createCommand(ChannelSession channel, String command) {
            if (command != null && !command.isBlank()) {
                SshAudit.bridgeRejected(peerIp(channel.getSession()), "exec_denied");
                throw new IllegalStateException("Only the interactive console is supported");
            }
            ServerSession session = channel.getSession();
            String instanceId = session.getAttribute(SESSION_INSTANCE_ID);
            if (instanceId == null) {
                SshAudit.bridgeRejected(peerIp(session), "no_authenticated_instance");
                throw new IllegalStateException("SSH console is not available");
            }
            if (MENU_SESSION_ID.equals(instanceId)) {
                if (!Config.hasMenuPassword()) {
                    SshAudit.bridgeRejected(peerIp(session), "menu_disabled");
                    throw new IllegalStateException("SSH menu is not available");
                }
                return new MenuTuiCommand();
            }
            Config.InstanceConfig cfg = Config.getInstanceConfig(instanceId);
            if (cfg == null || !cfg.sshEnabled) {
                SshAudit.bridgeRejected(peerIp(session), "instance_disabled");
                throw new IllegalStateException("SSH console is not available");
            }
            ProcessInstance target = InstanceManager.getInstance().getInstance(instanceId);
            if (target == null || !target.isRunning()) {
                SshAudit.bridgeRejected(peerIp(session), "instance_not_running");
                throw new IllegalStateException("SSH console is not available");
            }
            return new InstanceConsoleCommand(target);
        }
    }
}
