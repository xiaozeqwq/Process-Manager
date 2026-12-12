package com.xiaoze_qwq_.processmanager.config;

import com.moandjiezana.toml.Toml;
import com.moandjiezana.toml.TomlWriter;
import com.xiaoze_qwq_.processmanager.ProcessManager;
import com.xiaoze_qwq_.processmanager.crypto.PasswordCipherRegistry;
import com.xiaoze_qwq_.processmanager.secret.SecretStore;
import dev.architectury.platform.Platform;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;

public class Config {
    private static final Path CONFIG_PATH = Platform.getConfigFolder().resolve("pm_config.toml");
    private static final Path SSH_KEYS_DIR = Platform.getConfigFolder().resolve(".ssh");
    private static final Path SSH_DEFAULT_FILE = Platform.getConfigFolder().resolve("pm_ssh_default");
    private static volatile byte[] secretKey;

    /**
     * 敏感凭证文件名引用（仅随机文件名，真实哈希存放于 .pmsecrets/ 内）。为空表示未设置。
     * 这些引用会持久化到 pm_config.toml，绝不包含明文或哈希本身。
     */
    private static volatile String passwordHashFile = "";
    private static volatile String secretKeyFile = "";

    private static final SecureRandom RNG = new SecureRandom();
    public static final int MIN_PASSWORD_LENGTH = 6;
    public static final int MAX_PASSWORD_LENGTH = 128;

    public static final ExecutorService HASH_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PM-Hash");
        t.setDaemon(true);
        return t;
    });

    private static InstanceConfig defaultConfig;
    private static Map<String, InstanceConfig> instances = new ConcurrentHashMap<>();
    private static volatile String sshDefaultInstance = null;

    private static volatile String passwordHash = "";

    /** SSH 保留用户名：登录后进入 TUI 菜单而不是实例控制台。实例名禁止占用。 */
    public static final String SSH_MENU_USERNAME = "menu";
    private static volatile String menuPasswordHash = "";
    /** 菜单密码在秘密存储中的随机文件名引用（配置仅存此名，绝不存哈希）。 */
    private static volatile String menuPasswordHashFile = "";

    /** 新哈希使用的默认算法 id，必须已在 {@link PasswordCipherRegistry} 注册。 */
    private static volatile String hashAlgorithm = "bcrypt";

    private static int verifyMaxAttempts = 5;
    private static int verifyLockoutSeconds = 60;
    private static final Map<UUID, long[]> verifyFailures = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService verifyFailureCleaner = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "PM-VerifyFailureCleaner");
        t.setDaemon(true);
        return t;
    });

    /** 清理已过锁定时间的验证失败记录，防止 Map 无限增长。 */
    private static void purgeVerifyFailures() {
        long now = System.currentTimeMillis();
        long cutoff = now - verifyLockoutSeconds * 1000L;
        verifyFailures.entrySet().removeIf(e -> {
            long[] rec = e.getValue();
            return rec[1] > 0 && rec[1] < cutoff;
        });
    }

    // ==================== Cookie 令牌 HMAC 密钥 ====================
    private static void loadOrCreateSecretKey() {
        try {
            SecretStore.initialize();
            if (secretKeyFile != null && !secretKeyFile.isEmpty() && SecretStore.exists(secretKeyFile)) {
                byte[] decoded = Base64.getDecoder().decode(SecretStore.read(secretKeyFile));
                if (decoded.length > 0) {
                    secretKey = decoded;
                    return;
                }
            }
            byte[] key = new byte[64];
            RNG.nextBytes(key);
            String encoded = Base64.getEncoder().encodeToString(key);
            if (secretKeyFile != null && !secretKeyFile.isEmpty()) {
                SecretStore.overwrite(secretKeyFile, encoded);
            } else {
                secretKeyFile = SecretStore.storeNew(encoded);
                saveToml();
            }
            secretKey = key;
            ProcessManager.LOGGER.info("Generated new PM secret key in isolated secret store.");
        } catch (SecretStore.SecretStoreException e) {
            // 失败关闭：无法读写隔离存储时不生成伪造密钥，置空并记录；getSecretKey 将抛错。
            ProcessManager.LOGGER.error("[SECURITY] Secret store unavailable; refusing to load/create secret key", e);
            secretKey = new byte[0];
        } catch (Exception e) {
            ProcessManager.LOGGER.error("Failed to load or create PM secret key", e);
            secretKey = new byte[0];
        }
    }

    /**
     * 获取全局 HMAC 机密。为保证失败关闭（fail-closed），当机密不可用（空）时抛出异常，
     * 调用方必须据此拒绝签发/校验令牌与构建完整性基线，绝不能以空密钥继续运算。
     */
    public static byte[] getSecretKey() {
        byte[] key = secretKey;
        if (key != null && key.length > 0) return key;
        synchronized (Config.class) {
            key = secretKey;
            if (key != null && key.length > 0) return key;
            loadOrCreateSecretKey();
            key = secretKey;
            if (key == null || key.length == 0) {
                throw new IllegalStateException(
                        "PM secret key is unavailable (isolated secret store unhealthy); refusing to proceed");
            }
            return key;
        }
    }

    /** 机密是否可用（供调用方预先判断，避免异常路径）。 */
    public static boolean isSecretKeyAvailable() {
        byte[] key = secretKey;
        if (key != null && key.length > 0) return true;
        try {
            return getSecretKey().length > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }
    private static void writeAtomically(Path target, byte[] content) throws IOException {
        Path parent = target.getParent();
        Path temp = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            Files.write(temp, content);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void setFilePermissions600(Path path) {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException e) {
            // 文件系统不支持 POSIX 权限时忽略
        }
    }

    // ==================== 密码管理（算法模块化，自动识别旧格式） ====================
    private static String hashPassword(char[] plain) {
        return PasswordCipherRegistry.hash(plain);
    }

    private static boolean verifyStoredPassword(char[] plain, String stored) {
        return PasswordCipherRegistry.verify(plain, stored);
    }

    private static void loadPasswordHash() {
        passwordHash = "";
        if (passwordHashFile == null || passwordHashFile.isEmpty()) {
            return;
        }
        try {
            SecretStore.initialize();
            if (SecretStore.exists(passwordHashFile)) {
                passwordHash = SecretStore.read(passwordHashFile);
            }
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("[SECURITY] Failed to read main password from secret store; treating as unset", e);
            passwordHash = "";
        }
    }

    public static boolean hasPassword() {
        return passwordHash != null && !passwordHash.isEmpty();
    }

    public static boolean verifyPassword(char[] plain) {
        if (!hasPassword() || plain == null) return false;
        // 主密码验证必须对应一个玩家 UUID，此处由调用方在传入前已校验锁定；
        // 这里只做哈希比对，锁定/失败记录在 verifyPasswordWithLock 中统一处理。
        return verifyStoredPassword(plain, passwordHash);
    }

    /**
     * 带失败次数限制的主密码验证。验证前先检查该 UUID 是否处于锁定期；
     * 验证失败则记录失败并可能触发锁定，验证成功则清除失败记录。
     *
     * @param uuid 玩家 UUID，用于失败计数与锁定
     * @param plain 待验证的明文密码（字符数组，调用方负责使用后清零）
     * @return 密码是否正确
     */
    public static boolean verifyPasswordWithLock(UUID uuid, char[] plain) {
        if (!hasPassword() || plain == null || uuid == null) return false;
        long remaining = getVerifyLockRemaining(uuid);
        if (remaining > 0) {
            return false;
        }
        boolean ok = verifyStoredPassword(plain, passwordHash);
        if (ok) {
            clearVerifyFailures(uuid);
        } else {
            recordVerifyFailure(uuid);
        }
        return ok;
    }

    public static CompletableFuture<Boolean> verifyPasswordAsync(char[] plain) {
        return CompletableFuture.supplyAsync(() -> verifyPassword(plain), HASH_EXECUTOR);
    }

    public static void setPassword(char[] pw) {
        if (pw == null) return;
        String stored = hashPassword(pw);
        try {
            SecretStore.initialize();
            if (passwordHashFile != null && !passwordHashFile.isEmpty() && SecretStore.exists(passwordHashFile)) {
                SecretStore.overwrite(passwordHashFile, stored);
            } else {
                passwordHashFile = SecretStore.storeNew(stored);
                saveToml();
            }
            passwordHash = stored;
            ProcessManager.LOGGER.info("Password stored (hash) in isolated secret store.");
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("[SECURITY] Failed to persist password to secret store", e);
        }
    }

    public static void clearPassword() {
        try {
            if (passwordHashFile != null && !passwordHashFile.isEmpty()) {
                SecretStore.delete(passwordHashFile);
            }
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("Failed to remove password secret file", e);
        }
        passwordHashFile = "";
        passwordHash = "";
        verifyFailures.clear();
        saveToml();
        ProcessManager.LOGGER.info("Password removed.");
    }

    // ==================== 验证失败限制 ====================
    public static int getVerifyMaxAttempts() { return verifyMaxAttempts; }
    public static int getVerifyLockoutSeconds() { return verifyLockoutSeconds; }

    public static long getVerifyLockRemaining(UUID uuid) {
        long[] rec = verifyFailures.get(uuid);
        if (rec == null) return 0;
        return Math.max(0, rec[1] - System.currentTimeMillis());
    }

    public static void recordVerifyFailure(UUID uuid) {
        long[] rec = verifyFailures.computeIfAbsent(uuid, k -> new long[2]);
        rec[0]++;
        if (rec[0] >= verifyMaxAttempts) {
            rec[1] = System.currentTimeMillis() + verifyLockoutSeconds * 1000L;
            rec[0] = 0;
        }
    }

    public static void clearVerifyFailures(UUID uuid) {
        verifyFailures.remove(uuid);
    }

    // ==================== 实例 SSH 配置（模块化哈希 / 公钥） ====================
    public static final String SSH_AUTH_PASSWORD = "password";
    public static final String SSH_AUTH_PUBLICKEY = "publickey";

    public static String normalizeSshAuthMode(String mode) {
        return SSH_AUTH_PUBLICKEY.equalsIgnoreCase(mode == null ? "" : mode.trim())
                ? SSH_AUTH_PUBLICKEY : SSH_AUTH_PASSWORD;
    }

    /** 设置某实例的 SSH 密码（用当前默认算法模块哈希后写入隔离秘密存储，配置仅保存随机文件名引用）。 */
    public static boolean setInstanceSshPassword(String id, char[] plain) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null || plain == null || plain.length == 0) return false;
        if (!isValidSshPassword(plain)) return false;
        String stored = hashPassword(plain);
        try {
            SecretStore.initialize();
            if (cfg.sshPasswordHashFile != null && !cfg.sshPasswordHashFile.isEmpty()
                    && SecretStore.exists(cfg.sshPasswordHashFile)) {
                SecretStore.overwrite(cfg.sshPasswordHashFile, stored);
            } else {
                cfg.sshPasswordHashFile = SecretStore.storeNew(stored);
            }
            cfg.sshPasswordHash = stored;
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("[SECURITY] Failed to persist instance SSH password", e);
            return false;
        }
        saveToml();
        return true;
    }

    /** 清除某实例的 SSH 密码。密码模式下同时停用 SSH。 */
    public static void clearInstanceSshPassword(String id) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null) return;
        try {
            if (cfg.sshPasswordHashFile != null && !cfg.sshPasswordHashFile.isEmpty()) {
                SecretStore.delete(cfg.sshPasswordHashFile);
            }
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.warn("Failed to delete instance SSH password secret", e);
        }
        cfg.sshPasswordHashFile = "";
        cfg.sshPasswordHash = "";
        if (SSH_AUTH_PASSWORD.equals(normalizeSshAuthMode(cfg.sshAuthMode))) {
            cfg.sshEnabled = false;
        }
        saveToml();
    }

    /** 校验某实例的 SSH 密码（按存储格式自动识别算法模块）。 */
    public static boolean verifyInstanceSshPassword(String id, char[] plain) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null) return false;
        return verifyStoredPassword(plain, cfg.sshPasswordHash);
    }

    /** 切换某实例的 SSH 认证方式：password 或 publickey。 */
    public static boolean setInstanceSshAuthMode(String id, String mode) {
        InstanceConfig cfg = instances.get(id);
        String normalized = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (cfg == null || !isValidSshAuthMode(normalized)) return false;
        if (SSH_AUTH_PUBLICKEY.equals(normalized) && countSshAuthorizedKeys(id) == 0) return false;
        if (SSH_AUTH_PUBLICKEY.equals(normalized) && isSshDefaultInstance(id)) return false;
        if (SSH_AUTH_PASSWORD.equals(normalized)
                && (cfg.sshPasswordHash == null || cfg.sshPasswordHash.isEmpty())) return false;
        cfg.sshAuthMode = normalized;
        saveToml();
        return true;
    }

    private static boolean isValidSshAuthMode(String mode) {
        return SSH_AUTH_PASSWORD.equals(mode) || SSH_AUTH_PUBLICKEY.equals(mode);
    }

    /** SSH / 菜单密码规则：长度 12–64，且不含首尾空白或内部空白（按字符数组判定，避免生成 String）。 */
    private static boolean isValidSshPassword(char[] plain) {
        if (plain == null || plain.length < 12 || plain.length > 64) return false;
        if (Character.isWhitespace(plain[0]) || Character.isWhitespace(plain[plain.length - 1])) return false;
        for (char c : plain) {
            if (Character.isWhitespace(c)) return false;
        }
        return true;
    }

    /** 该实例是否已具备当前认证方式所需凭据。 */
    public static boolean isSshAuthReady(InstanceConfig cfg) {
        if (cfg == null) return false;
        if (SSH_AUTH_PUBLICKEY.equals(normalizeSshAuthMode(cfg.sshAuthMode))) {
            return countSshAuthorizedKeys(cfg.id) > 0;
        }
        return cfg.sshPasswordHash != null && !cfg.sshPasswordHash.isEmpty();
    }

    /**
     * 启用或停用某实例的 SSH。支持多个实例同时启用；启用前必须已配置对应认证凭据。
     */
    public static boolean setInstanceSshEnabled(String id, boolean enabled) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null) return false;
        if (enabled && !isSshAuthReady(cfg)) return false;
        cfg.sshEnabled = enabled;
        saveToml();
        saveSshDefault();
        return true;
    }

    /** 已启用 SSH 的实例列表。 */
    public static List<InstanceConfig> getSshEnabledInstances() {
        List<InstanceConfig> enabled = new ArrayList<>();
        for (InstanceConfig cfg : instances.values()) {
            if (cfg.sshEnabled) enabled.add(cfg);
        }
        return enabled;
    }

    /** 是否存在已开启 SSH 的实例。 */
    public static boolean hasEnabledSshInstance() {
        for (InstanceConfig cfg : instances.values()) {
            if (cfg.sshEnabled) return true;
        }
        return false;
    }

    /** 内嵌 SSH 服务端是否需要启动：任一实例启用 SSH，或菜单密码已设置。 */
    public static boolean isSshServerNeeded() {
        return hasEnabledSshInstance() || hasMenuPassword();
    }

    // ==================== SSH 菜单密码（用户名 menu，独立于所有实例密码） ====================

    /** 菜单是否已启用（菜单密码已设置）。 */
    public static boolean hasMenuPassword() {
        return menuPasswordHash != null && !menuPasswordHash.isEmpty();
    }

    /** 设置菜单密码；仅能在游戏外（服务器控制台命令）调用，TUI 菜单内禁止修改任何密码。 */
    public static boolean setMenuPassword(char[] plain) {
        if (plain == null || plain.length == 0) return false;
        if (!isValidSshPassword(plain)) return false;
        String stored = hashPassword(plain);
        try {
            SecretStore.initialize();
            if (menuPasswordHashFile != null && !menuPasswordHashFile.isEmpty()
                    && SecretStore.exists(menuPasswordHashFile)) {
                SecretStore.overwrite(menuPasswordHashFile, stored);
            } else {
                menuPasswordHashFile = SecretStore.storeNew(stored);
            }
            menuPasswordHash = stored;
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("[SECURITY] Failed to persist menu password", e);
            return false;
        }
        saveToml();
        return true;
    }

    /** 清除菜单密码：菜单登录随即禁用。 */
    public static void clearMenuPassword() {
        try {
            if (menuPasswordHashFile != null && !menuPasswordHashFile.isEmpty()) {
                SecretStore.delete(menuPasswordHashFile);
            }
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.warn("Failed to delete menu password secret", e);
        }
        menuPasswordHashFile = "";
        menuPasswordHash = "";
        saveToml();
    }

    /** 校验菜单密码。 */
    public static boolean verifyMenuPassword(char[] plain) {
        return hasMenuPassword() && verifyStoredPassword(plain, menuPasswordHash);
    }

    // ==================== 默认哈希算法配置 ====================

    /** 当前生成新哈希使用的算法 id（来自 [hashing] algorithm）。 */
    public static String getHashAlgorithm() {
        return PasswordCipherRegistry.getDefaultId();
    }

    /** 已注册的全部算法 id。 */
    public static List<String> getRegisteredHashAlgorithms() {
        return PasswordCipherRegistry.ids();
    }

    /** 切换默认哈希算法，仅影响之后生成的新密码哈希。 */
    public static boolean setHashAlgorithm(String id) {
        if (!PasswordCipherRegistry.setDefault(id)) return false;
        hashAlgorithm = PasswordCipherRegistry.getDefaultId();
        saveToml();
        return true;
    }

    /** 配置里的算法不可用时回退 bcrypt，保证总能生成新哈希。 */
    private static void applyHashAlgorithm(String configured) {
        hashAlgorithm = configured == null || configured.isBlank() ? "bcrypt" : configured.trim();
        if (!PasswordCipherRegistry.setDefault(hashAlgorithm)) {
            boolean unavailableOptional = PasswordCipherRegistry.isOptionalAlgorithm(hashAlgorithm);
            if (!unavailableOptional) {
                ProcessManager.LOGGER.warn("Unknown hash algorithm '{}'; falling back to bcrypt.", hashAlgorithm);
            }
            hashAlgorithm = "bcrypt";
            PasswordCipherRegistry.setDefault("bcrypt");
        }
    }

    /** 按 SSH 用户名解析实例：支持实例编号或实例名称（不区分大小写）。保留用户名 menu 永远不映射到实例。 */
    public static InstanceConfig findSshInstance(String username) {
        if (username == null) return null;
        String value = username.trim();
        if (value.isEmpty() || isMenuUsername(value)) return null;
        if (value.matches("\\d+")) return instances.get(value);
        for (InstanceConfig cfg : instances.values()) {
            if (cfg.name != null && cfg.name.equalsIgnoreCase(value)) return cfg;
        }
        return null;
    }

    /** 该用户名是否为菜单保留用户名（不区分大小写）。 */
    public static boolean isMenuUsername(String username) {
        return username != null && SSH_MENU_USERNAME.equalsIgnoreCase(username.trim());
    }

    /** /pm 的一级子命令字面量；实例名与之冲突会导致该实例无法按名称访问，应在加载时拒绝。 */
    private static final Set<String> RESERVED_COMMAND_NAMES = Set.of(
            "verify", "reload", "set", "unset", "status", "auth", "menu", "hash");

    /** 实例名是否与 /pm 子命令字面量冲突（不区分大小写）。 */
    private static boolean isReservedCommandName(String name) {
        return name != null && RESERVED_COMMAND_NAMES.contains(name.trim().toLowerCase(Locale.ROOT));
    }

    /** 某实例是否可作为默认实例：已启用 SSH、使用密码认证且已设置密码。 */
    private static boolean isSshDefaultEligible(InstanceConfig cfg) {
        return cfg != null
                && cfg.sshEnabled
                && SSH_AUTH_PASSWORD.equals(normalizeSshAuthMode(cfg.sshAuthMode))
                && cfg.sshPasswordHash != null
                && !cfg.sshPasswordHash.isEmpty();
    }

    /** 未匹配用户名时使用的默认实例；未配置或当前不合格时返回 null。 */
    public static String getSshDefaultInstance() {
        InstanceConfig cfg = sshDefaultInstance == null ? null : instances.get(sshDefaultInstance);
        return isSshDefaultEligible(cfg) ? cfg.id : null;
    }

    /** 配置中指定的默认实例编号，可能当前不合格或已停用。 */
    public static String getSshDefaultInstanceConfigured() {
        return sshDefaultInstance == null || sshDefaultInstance.isEmpty() ? null : sshDefaultInstance;
    }

    /** 该实例是否为配置指定的默认实例（即使当前停用或暂不合格）。 */
    public static boolean isSshDefaultInstance(String id) {
        return id != null && id.equals(sshDefaultInstance);
    }

    /** 清除默认实例：此后用户名无法匹配时直接拒绝，不再自动选择。 */
    public static void clearSshDefaultInstance() {
        sshDefaultInstance = "";
        saveToml();
        saveSshDefault();
    }

    public static boolean setSshDefaultInstance(String id) {
        InstanceConfig cfg = id == null ? null : instances.get(id);
        if (!isSshDefaultEligible(cfg)) return false;
        sshDefaultInstance = id;
        saveToml();
        saveSshDefault();
        return true;
    }

    /** 用户名匹配失败时回退到默认实例；公钥认证不使用此回退。保留用户名 menu 永不回退。 */
    public static InstanceConfig findSshInstanceWithFallback(String username) {
        if (isMenuUsername(username)) return null;
        InstanceConfig cfg = findSshInstance(username);
        if (cfg != null) return cfg;
        String defaultId = getSshDefaultInstance();
        return defaultId == null ? null : instances.get(defaultId);
    }

    private static void loadSshDefault() {
        Path path = SSH_DEFAULT_FILE;
        if (!Files.isRegularFile(path)) return;
        try {
            sshDefaultInstance = new String(Files.readAllBytes(path), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            ProcessManager.LOGGER.warn("Failed to read SSH default instance setting", e);
        }
    }

    private static void saveSshDefault() {
        try {
            if (SSH_DEFAULT_FILE.getParent() != null) {
                Files.createDirectories(SSH_DEFAULT_FILE.getParent());
            }
            String id = sshDefaultInstance;
            if (id == null) {
                return;
            }
            if (!id.isEmpty() && !instances.containsKey(id)) {
                ProcessManager.LOGGER.warn("SSH default instance {} no longer exists; clearing the setting.", id);
                sshDefaultInstance = "";
                id = "";
            }
            Files.write(SSH_DEFAULT_FILE, id.getBytes(StandardCharsets.UTF_8));
            setFilePermissions600(SSH_DEFAULT_FILE);
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to save SSH default instance setting", e);
        }
    }

    public static Path getSshKeysDirectory() {
        return SSH_KEYS_DIR;
    }

    public static Path getSshAuthorizedKeysPath(String id) {
        return SSH_KEYS_DIR.resolve(id + ".pub");
    }

    /** 读取某实例 authorized_keys 中的有效行（忽略空行与注释）。 */
    public static List<String> readSshAuthorizedKeys(String id) {
        Path path = getSshAuthorizedKeysPath(id);
        if (!Files.isRegularFile(path)) return new ArrayList<>();
        try {
            List<String> keys = new ArrayList<>();
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String trimmed = line == null ? "" : line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                keys.add(trimmed);
            }
            return keys;
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to read SSH authorized keys for instance {}", id, e);
            return new ArrayList<>();
        }
    }

    public static int countSshAuthorizedKeys(String id) {
        return readSshAuthorizedKeys(id).size();
    }

    /** 追加一条已规范化的公钥；重复公钥返回 false。 */
    public static boolean addSshAuthorizedKey(String id, String keyLine) {
        if (id == null || instances.get(id) == null || keyLine == null || keyLine.isBlank()) return false;
        String normalized = keyLine.trim();
        List<String> keys = readSshAuthorizedKeys(id);
        if (keys.contains(normalized)) return false;
        keys.add(normalized);
        return writeSshAuthorizedKeys(id, keys);
    }

    /** 按 1 起始的序号删除公钥。 */
    public static boolean removeSshAuthorizedKey(String id, int index) {
        if (id == null || instances.get(id) == null) return false;
        List<String> keys = readSshAuthorizedKeys(id);
        if (index < 1 || index > keys.size()) return false;
        keys.remove(index - 1);
        return writeSshAuthorizedKeys(id, keys);
    }

    private static boolean writeSshAuthorizedKeys(String id, List<String> keys) {
        try {
            Files.createDirectories(SSH_KEYS_DIR);
            setDirectoryPermissions700(SSH_KEYS_DIR);
            Path file = getSshAuthorizedKeysPath(id);
            StringBuilder content = new StringBuilder();
            for (String key : keys) {
                content.append(key).append('\n');
            }
            Files.write(file, content.toString().getBytes(StandardCharsets.UTF_8));
            setFilePermissions600(file);
            return true;
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to write SSH authorized keys for instance {}", id, e);
            return false;
        }
    }

    private static void setDirectoryPermissions700(Path path) {
        try {
            Files.setPosixFilePermissions(path, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));
        } catch (UnsupportedOperationException | IOException e) {
            // 文件系统不支持 POSIX 权限时忽略
        }
    }

    /** 加载配置时规范化认证方式，并停用缺少凭据的实例。 */
    private static void normalizeSshInstances() {
        for (InstanceConfig cfg : instances.values()) {
            cfg.sshAuthMode = normalizeSshAuthMode(cfg.sshAuthMode);
            if (cfg.sshEnabled && !isSshAuthReady(cfg)) {
                cfg.sshEnabled = false;
                ProcessManager.LOGGER.warn("Instance {} has SSH enabled without valid {} credentials; SSH disabled.",
                        cfg.id, cfg.sshAuthMode);
            }
        }
    }

    // ==================== 配置数据类 ====================
    public static class InstanceConfig {
        public String id;
        public String name = "";
        public boolean autoStart = false;
        public int startupDelaySeconds = 0;
        public String workingDirectory = "";
        public String command = "";
        public String stopCommand = "";
        public Map<String, String> environment = new HashMap<>();

        public boolean autoRestart = true;
        public int exitCode = 0;
        /** "exitCode": 按退出码判定正常退出；"gracefulStop": 发送停止命令后若干秒内退出即视为正常退出 */
        public String exitDetectionMode = "exitCode";
        public int gracefulStopTimeoutSeconds = 10;
        public int statusRefreshSeconds = 2;
        public boolean enableProcessMonitor = true;
        public boolean enableNetworkMonitor = true;
        public int historyLimit = 2000;
        public boolean outputAlone = false;
        public boolean outputWithTime = true;
        public String outputTimeFormat = "HH:mm:ss";
        public int chartMaxPoints = 60;

        /** 是否允许该实例通过 SSH 接入其控制台（与 Minecraft 共用端口）。支持多实例同时启用。 */
        public boolean sshEnabled = false;
        /** SSH 认证方式："password" 或 "publickey"。 */
        public String sshAuthMode = SSH_AUTH_PASSWORD;
        /** SSH 密码哈希（算法模块化，格式自带算法前缀，默认 bcrypt $2b$），不存明文。 */
        public String sshPasswordHash = "";
        /** 该实例 SSH 密码在秘密存储中的随机文件名引用；配置持久化此字段而非哈希本身。 */
        public String sshPasswordHashFile = "";

        /**
         * 权限防护确认：是否允许在高权限服务器（root/管理员）下启动本实例的受管进程。
         * 默认 false（高权限时拒绝启动）。仅能由控制台指令修改。
         */
        public boolean allowElevatedRun = false;
        /**
         * 确认高权限运行时尝试降权到的低权限用户。为空或不可用时 confirm 无效、仍拒绝启动。
         */
        public String privilegedDropUser = "";

        /** 文件完整性监控（File Integrity Monitoring）配置。 */
        public IntegrityConfig integrity = new IntegrityConfig();
    }

    /**
     * 通用、配置驱动的完整性监控设置。保护范围完全由 {@code mode} 与 {@code patterns} 决定，
     * 不包含任何具体业务文件名。
     */
    public static class IntegrityConfig {
        /** 是否启用完整性监控。 */
        public boolean enabled = true;
        /** 匹配模式（Pattern matching）："include" 仅校验白名单，其余值（默认 "exclude"）校验除黑名单外全部。 */
        public String mode = "exclude";
        /** Glob 模式列表（受保护文件筛选依据）。 */
        public java.util.List<String> patterns = new java.util.ArrayList<>();

        public IntegrityConfig copy() {
            IntegrityConfig c = new IntegrityConfig();
            c.enabled = enabled;
            c.mode = mode;
            c.patterns = new java.util.ArrayList<>(patterns == null ? java.util.List.of() : patterns);
            return c;
        }
    }

    // ==================== 加载 ====================
    public static void load() {
        loadSshDefault();
        if (!Files.exists(CONFIG_PATH)) {
            defaultConfig = new InstanceConfig();
            instances.clear();
            InstanceConfig defInst = new InstanceConfig();
            defInst.id = "1";
            defInst.name = "instance-1";
            instances.put("1", defInst);
            saveToml();
            loadPasswordHash();
            return;
        }

        try (Reader reader = new InputStreamReader(Files.newInputStream(CONFIG_PATH), StandardCharsets.UTF_8)) {
            Toml toml = new Toml().read(reader);

            Toml verifyTable = toml.getTable("verify");
            if (verifyTable != null) {
                Long maxAttempts = verifyTable.getLong("maxAttempts");
                if (maxAttempts != null && maxAttempts > 0) verifyMaxAttempts = maxAttempts.intValue();
                Long lockoutSeconds = verifyTable.getLong("lockoutSeconds");
                if (lockoutSeconds != null && lockoutSeconds > 0) verifyLockoutSeconds = lockoutSeconds.intValue();
            }

            Toml hashingTable = toml.getTable("hashing");
            if (hashingTable != null) {
                String algorithm = hashingTable.getString("algorithm");
                if (algorithm != null && !algorithm.isBlank()) {
                    hashAlgorithm = algorithm.trim();
                }
            }
            applyHashAlgorithm(hashAlgorithm);

            Toml menuTable = toml.getTable("menu");
            if (menuTable != null) {
                String menuHashFile = menuTable.getString("passwordHashFile");
                menuPasswordHashFile = menuHashFile == null ? "" : menuHashFile.trim();
            }
            // 从隔离秘密存储解析菜单密码哈希（失败关闭：读不到即视为未设置）。
            menuPasswordHash = resolveSecret(menuPasswordHashFile);

            Toml securityTable = toml.getTable("security");
            if (securityTable != null) {
                passwordHashFile = blankToEmpty(securityTable.getString("passwordFile"));
                secretKeyFile = blankToEmpty(securityTable.getString("secretKeyFile"));
            }

            defaultConfig = parseInstanceConfig(toml.getTable("default"), "default");

            instances.clear();
            List<Toml> instanceTables = toml.getTables("instances");
            if (instanceTables != null) {
                ensureDefaultConfig();
                for (Toml instToml : instanceTables) {
                    String id = instToml.getString("id", "");
                    if (id.isEmpty()) continue;
                    InstanceConfig cfg = parseInstanceConfig(instToml, id);
                    cfg.id = id;
                    mergeWithDefault(cfg);
                    instances.put(id, cfg);
                }
            }
            if (instances.isEmpty()) {
                InstanceConfig defInst = new InstanceConfig();
                defInst.id = "1";
                defInst.name = "instance-1";
                mergeWithDefault(defInst);
                instances.put("1", defInst);
            }

            // ==================== 实例校验 ====================
            Iterator<Map.Entry<String, InstanceConfig>> it = instances.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, InstanceConfig> entry = it.next();
                String id = entry.getKey();
                InstanceConfig cfg = entry.getValue();

                if (!id.matches("\\d+")) {
                    ProcessManager.LOGGER.error("Instance ID '{}' is not a pure number. Skipping instance.", id);
                    it.remove();
                    continue;
                }

                if (cfg.name != null && cfg.name.matches("\\d+")) {
                    ProcessManager.LOGGER.error("Instance '{}' has a numeric name '{}'. Please use a non-numeric name.", id, cfg.name);
                    it.remove();
                    continue;
                }

                if (isMenuUsername(cfg.name)) {
                    ProcessManager.LOGGER.error("Instance '{}' uses the reserved SSH username '{}' as its name. Please rename it. Skipping instance.", id, cfg.name);
                    it.remove();
                    continue;
                }

                if (isReservedCommandName(cfg.name)) {
                    ProcessManager.LOGGER.error("Instance '{}' uses the reserved command name '{}'. Brigadier matches '/pm {}' to the subcommand, so this instance would be unreachable by name. Please rename it. Skipping instance.",
                            id, cfg.name, cfg.name);
                    it.remove();
                    continue;
                }

                String lowerName = (cfg.name != null ? cfg.name : "").toLowerCase(Locale.ROOT);
                for (Map.Entry<String, InstanceConfig> other : instances.entrySet()) {
                    if (other.getKey().equals(id)) continue;
                    String otherLower = (other.getValue().name != null ? other.getValue().name : "").toLowerCase(Locale.ROOT);
                    if (lowerName.equals(otherLower)) {
                        ProcessManager.LOGGER.error("Duplicate instance name '{}' (case-insensitive) between instances '{}' and '{}'. Skipping instance '{}'.",
                                cfg.name, id, other.getKey(), id);
                        it.remove();
                        break;
                    }
                }
            }

            normalizeSshInstances();
            saveToml();
            saveSshDefault();
            loadPasswordHash();
        } catch (Exception e) {
            ProcessManager.LOGGER.error("Failed to load pm_config.toml, using defaults", e);
            // 读取/解析失败：先把疑似损坏的原配置备份为 .bak，再用默认配置覆盖，避免下次启动重复报错。
            backupBrokenConfig();
            defaultConfig = new InstanceConfig();
            instances.clear();
            InstanceConfig defInst = new InstanceConfig();
            defInst.id = "1";
            defInst.name = "instance-1";
            instances.put("1", defInst);
            try {
                saveToml();
            } catch (Exception saveError) {
                ProcessManager.LOGGER.error("Failed to overwrite broken pm_config.toml with defaults", saveError);
            }
        }
    }

    /**
     * 将当前损坏/无法解析的配置文件复制为 {@code pm_config.toml.bak}（若已存在则追加时间戳避免覆盖）。
     * 备份失败不阻断启动，仅记录错误。
     */
    private static void backupBrokenConfig() {
        if (!Files.isRegularFile(CONFIG_PATH)) return;
        try {
            Path backup = CONFIG_PATH.resolveSibling(CONFIG_PATH.getFileName().toString() + ".bak");
            if (Files.exists(backup)) {
                backup = CONFIG_PATH.resolveSibling(
                        CONFIG_PATH.getFileName().toString() + ".bak." + System.currentTimeMillis());
            }
            Files.copy(CONFIG_PATH, backup, StandardCopyOption.COPY_ATTRIBUTES);
            setFilePermissions600(backup);
            ProcessManager.LOGGER.warn("Backed up unreadable pm_config.toml to {}", backup.getFileName());
        } catch (Exception backupError) {
            ProcessManager.LOGGER.error("Failed to back up broken pm_config.toml", backupError);
        }
    }

    private static InstanceConfig parseInstanceConfig(Toml table, String fallbackId) {
        InstanceConfig cfg = new InstanceConfig();
        if (table == null) return cfg;
        cfg.id = table.getString("id", fallbackId);
        cfg.name = table.getString("name", "");
        cfg.autoStart = table.getBoolean("autoStart", false);
        cfg.startupDelaySeconds = table.getLong("startupDelaySeconds", 0L).intValue();
        cfg.workingDirectory = table.getString("workingDirectory", "");
        cfg.command = table.getString("command", "");
        cfg.stopCommand = table.getString("stopCommand", "");
        cfg.environment = parseEnvironment(table);
        cfg.autoRestart = table.getBoolean("autoRestart", true);
        cfg.exitCode = table.getLong("exitCode", 0L).intValue();
        cfg.exitDetectionMode = table.getString("exitDetectionMode", "exitCode");
        cfg.gracefulStopTimeoutSeconds = table.getLong("gracefulStopTimeoutSeconds", 10L).intValue();
        cfg.statusRefreshSeconds = table.getLong("statusRefreshSeconds", 2L).intValue();
        cfg.enableProcessMonitor = table.getBoolean("enableProcessMonitor", true);
        cfg.enableNetworkMonitor = table.getBoolean("enableNetworkMonitor", true);
        cfg.historyLimit = table.getLong("historyLimit", 2000L).intValue();
        warnDeprecatedLogFields(table, cfg.id);
        cfg.outputAlone = table.getBoolean("outputAlone", false);
        cfg.outputWithTime = table.getBoolean("outputWithTime", true);
        cfg.outputTimeFormat = table.getString("outputTimeFormat", "HH:mm:ss");
        cfg.chartMaxPoints = table.getLong("chartMaxPoints", 60L).intValue();
        if (cfg.chartMaxPoints < 10) cfg.chartMaxPoints = 60;
        cfg.sshEnabled = table.getBoolean("sshEnabled", false);
        String authMode = table.getString("sshAuthMode", SSH_AUTH_PASSWORD);
        if (authMode == null || authMode.isBlank()) {
            cfg.sshAuthMode = SSH_AUTH_PASSWORD;
        } else if (!isValidSshAuthMode(authMode.trim().toLowerCase(Locale.ROOT))) {
            ProcessManager.LOGGER.warn("Instance '{}' has invalid sshAuthMode '{}'; using password.", fallbackId, authMode);
            cfg.sshAuthMode = SSH_AUTH_PASSWORD;
        } else {
            cfg.sshAuthMode = authMode.trim().toLowerCase(Locale.ROOT);
        }
        cfg.sshPasswordHashFile = blankToEmpty(table.getString("sshPasswordHashFile"));
        cfg.allowElevatedRun = table.getBoolean("allowElevatedRun", false);
        cfg.privilegedDropUser = blankToEmpty(table.getString("privilegedDropUser"));
        // 从隔离秘密存储解析 SSH 密码哈希（失败关闭：读不到即视为未设置）。
        cfg.sshPasswordHash = resolveSecret(cfg.sshPasswordHashFile);
        // 兼容旧版内联字段：检测到即告警并要求迁移（不直接使用，避免哈希留在配置里）。
        String legacySshHash = table.getString("sshPasswordHash", "");
        if (legacySshHash != null && !legacySshHash.isBlank()) {
            ProcessManager.LOGGER.warn("Instance '{}' still stores an inline sshPasswordHash in pm_config.toml; "
                    + "it is ignored for security. Re-set the SSH password to migrate it into the isolated secret store.",
                    fallbackId);
        }
        cfg.integrity = parseIntegrityConfig(table.getTable("integrity"));
        if (table.getString("sshUser") != null) {
            ProcessManager.LOGGER.warn("Instance '{}' contains deprecated field 'sshUser' which is ignored.", fallbackId);
        }
        if (table.getString("executablePath") != null || table.toMap().containsKey("arguments")) {
            ProcessManager.LOGGER.warn("Instance '{}' contains deprecated fields 'executablePath'/'arguments' which are ignored. Use 'command' instead.", fallbackId);
        }
        if (table.getString("compressionStrategy") != null) {
            ProcessManager.LOGGER.warn("Instance '{}' contains deprecated field 'compressionStrategy' which is ignored.", fallbackId);
        }
        if (table.getLong("scheduledCompressionMinutes") != null) {
            ProcessManager.LOGGER.warn("Instance '{}' contains deprecated field 'scheduledCompressionMinutes' which is ignored.", fallbackId);
        }
        return cfg;
    }

    /** 解析 [instances.integrity] 子表；缺失时返回默认（启用、exclude、空模式列表）。 */
    private static IntegrityConfig parseIntegrityConfig(Toml table) {
        IntegrityConfig cfg = new IntegrityConfig();
        if (table == null) return cfg;
        cfg.enabled = table.getBoolean("enabled", true);
        String mode = table.getString("mode", "exclude");
        cfg.mode = normalizeIntegrityMode(mode);
        List<Object> raw = table.getList("patterns");
        if (raw != null) {
            for (Object o : raw) {
                if (o != null) {
                    String s = String.valueOf(o).trim();
                    if (!s.isEmpty()) cfg.patterns.add(s);
                }
            }
        }
        return cfg;
    }

    /** 归一化匹配模式：仅 "include" 视为白名单，其余一律按 "exclude" 处理（默认放行改为默认保护）。 */
    public static String normalizeIntegrityMode(String mode) {
        return "include".equalsIgnoreCase(mode == null ? "" : mode.trim()) ? "include" : "exclude";
    }

    /** 从隔离秘密存储解析凭证；引用为空或读取失败（含权限不达标）时返回空串（失败关闭）。 */
    private static String resolveSecret(String fileRef) {
        if (fileRef == null || fileRef.isEmpty()) return "";
        try {
            SecretStore.initialize();
            if (!SecretStore.exists(fileRef)) return "";
            return SecretStore.read(fileRef);
        } catch (SecretStore.SecretStoreException e) {
            ProcessManager.LOGGER.error("[SECURITY] Failed to read secret from isolated store; treating as unset", e);
            return "";
        }
    }

    private static String blankToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static void warnDeprecatedLogFields(Toml table, String id) {
        for (String field : List.of("logDirectory", "compressionFormat", "maxArchives", "saveLogTime", "timeFormat")) {
            if (table.toMap().containsKey(field)) {
                ProcessManager.LOGGER.warn("Instance '{}' contains deprecated field '{}' which is ignored; file logging has been removed.", id, field);
            }
        }
    }

    /** environment 直接走 table.toMap()，由 Toml 库反转义 */
    private static Map<String, String> parseEnvironment(Toml table) {
        Object envObj = table.toMap().get("environment");
        if (envObj instanceof Map<?, ?>) {
            Map<String, String> map = new HashMap<>();
            ((Map<?, ?>) envObj).forEach((k, v) -> map.put(String.valueOf(k), String.valueOf(v)));
            return map;
        }
        return new HashMap<>();
    }

    private static void ensureDefaultConfig() {
        if (defaultConfig == null) {
            defaultConfig = new InstanceConfig();
        }
    }

    private static void mergeWithDefault(InstanceConfig cfg) {
        ensureDefaultConfig();
        InstanceConfig defaults = defaultConfig;
        if (defaults == null) return;
        if (cfg.name == null || cfg.name.isEmpty()) cfg.name = defaults.name.isEmpty() ? cfg.id : defaults.name;
        if (cfg.command == null || cfg.command.isEmpty()) cfg.command = defaults.command;
        if (cfg.stopCommand == null) cfg.stopCommand = defaults.stopCommand;
        if (cfg.exitDetectionMode == null || cfg.exitDetectionMode.isEmpty()) cfg.exitDetectionMode = defaults.exitDetectionMode;
        if (cfg.gracefulStopTimeoutSeconds <= 0) cfg.gracefulStopTimeoutSeconds = defaults.gracefulStopTimeoutSeconds;
        if (cfg.environment.isEmpty() && !defaults.environment.isEmpty()) cfg.environment = defaults.environment;
        if (cfg.workingDirectory.isEmpty()) cfg.workingDirectory = defaults.workingDirectory;
        if (cfg.statusRefreshSeconds <= 0) cfg.statusRefreshSeconds = defaults.statusRefreshSeconds;
        if (cfg.historyLimit <= 0) cfg.historyLimit = defaults.historyLimit;
        if (cfg.exitCode < 0) cfg.exitCode = defaults.exitCode;
        if (cfg.sshPasswordHash == null) cfg.sshPasswordHash = "";
        if (cfg.sshPasswordHashFile == null) cfg.sshPasswordHashFile = "";
        cfg.sshAuthMode = normalizeSshAuthMode(cfg.sshAuthMode);
        if (cfg.integrity == null) cfg.integrity = defaults.integrity == null
                ? new IntegrityConfig() : defaults.integrity.copy();
    }

    // ==================== 保存（全部交给 TomlWriter） ====================
    public static void save() {
        saveToml();
        saveSshDefault();
    }

    private static void saveToml() {
        try {
            Map<String, Object> root = new LinkedHashMap<>();

            Map<String, Object> verify = new LinkedHashMap<>();
            verify.put("maxAttempts", (long) verifyMaxAttempts);
            verify.put("lockoutSeconds", (long) verifyLockoutSeconds);
            root.put("verify", verify);

            Map<String, Object> hashing = new LinkedHashMap<>();
            hashing.put("algorithm", PasswordCipherRegistry.getDefaultId());
            root.put("hashing", hashing);

            Map<String, Object> menu = new LinkedHashMap<>();
            menu.put("passwordHashFile", menuPasswordHashFile == null ? "" : menuPasswordHashFile);
            root.put("menu", menu);

            // 安全段：仅保存随机文件名引用，绝不含哈希或明文。
            Map<String, Object> security = new LinkedHashMap<>();
            security.put("passwordFile", passwordHashFile == null ? "" : passwordHashFile);
            security.put("secretKeyFile", secretKeyFile == null ? "" : secretKeyFile);
            root.put("security", security);

            root.put("default", instanceToMap(defaultConfig, true));

            List<Map<String, Object>> instanceList = new ArrayList<>();
            for (InstanceConfig cfg : instances.values()) {
                instanceList.add(instanceToMap(cfg, false));
            }
            root.put("instances", instanceList);

            TomlWriter writer = new TomlWriter();
            String body = writer.write(root);

            String content = "# PM Configuration (TOML)\n\n" + body;
            if (CONFIG_PATH.getParent() != null) {
                Files.createDirectories(CONFIG_PATH.getParent());
            }
            writeAtomically(CONFIG_PATH, content.getBytes(StandardCharsets.UTF_8));
            setFilePermissions600(CONFIG_PATH);
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to save pm_config.toml", e);
        }
    }

    private static Map<String, Object> instanceToMap(InstanceConfig cfg, boolean skipId) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (!skipId) m.put("id", cfg.id);
        m.put("name", cfg.name);
        m.put("autoStart", cfg.autoStart);
        m.put("startupDelaySeconds", (long) cfg.startupDelaySeconds);
        m.put("workingDirectory", cfg.workingDirectory);
        m.put("command", cfg.command);
        m.put("stopCommand", cfg.stopCommand);
        m.put("environment", new LinkedHashMap<>(cfg.environment));
        m.put("autoRestart", cfg.autoRestart);
        m.put("exitCode", (long) cfg.exitCode);
        m.put("exitDetectionMode", cfg.exitDetectionMode);
        m.put("gracefulStopTimeoutSeconds", (long) cfg.gracefulStopTimeoutSeconds);
        m.put("statusRefreshSeconds", (long) cfg.statusRefreshSeconds);
        m.put("enableProcessMonitor", cfg.enableProcessMonitor);
        m.put("enableNetworkMonitor", cfg.enableNetworkMonitor);
        m.put("historyLimit", (long) cfg.historyLimit);
        m.put("outputAlone", cfg.outputAlone);
        m.put("outputWithTime", cfg.outputWithTime);
        m.put("outputTimeFormat", cfg.outputTimeFormat);
        m.put("chartMaxPoints", (long) cfg.chartMaxPoints);
        m.put("sshEnabled", cfg.sshEnabled);
        m.put("sshAuthMode", normalizeSshAuthMode(cfg.sshAuthMode));
        // 仅保存随机文件名引用，绝不写入 SSH 密码哈希。
        m.put("sshPasswordHashFile", cfg.sshPasswordHashFile == null ? "" : cfg.sshPasswordHashFile);
        m.put("allowElevatedRun", cfg.allowElevatedRun);
        m.put("privilegedDropUser", cfg.privilegedDropUser == null ? "" : cfg.privilegedDropUser);
        m.put("integrity", integrityToMap(cfg.integrity));
        return m;
    }

    private static Map<String, Object> integrityToMap(IntegrityConfig integrity) {
        Map<String, Object> m = new LinkedHashMap<>();
        IntegrityConfig c = integrity == null ? new IntegrityConfig() : integrity;
        m.put("enabled", c.enabled);
        m.put("mode", normalizeIntegrityMode(c.mode));
        m.put("patterns", c.patterns == null ? new ArrayList<>() : new ArrayList<>(c.patterns));
        return m;
    }

    // ==================== 公共访问器 ====================
    public static Collection<InstanceConfig> getAllInstances() { return instances.values(); }
    public static InstanceConfig getInstanceConfig(String id) { return instances.get(id); }
    public static String[] getInstanceIds() { return instances.keySet().toArray(new String[0]); }
    public static boolean instanceExists(String id) { return instances.containsKey(id); }

    /** 持久化权限防护确认（仅控制台可调用，调用方负责二次确认与审计）。 */
    public static boolean setInstanceElevatedRun(String id, boolean allow, String dropUser) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null) return false;
        cfg.allowElevatedRun = allow;
        cfg.privilegedDropUser = dropUser == null ? "" : dropUser.trim();
        saveToml();
        return true;
    }

    public static void setInstanceField(String id, String field, Object value) {
        InstanceConfig cfg = instances.get(id);
        if (cfg == null) return;
        switch (field) {
            case "autoRestart": cfg.autoRestart = (boolean) value; break;
            case "exitCode": cfg.exitCode = (int) value; break;
            case "statusRefreshSeconds": cfg.statusRefreshSeconds = (int) value; break;
            case "enableProcessMonitor": cfg.enableProcessMonitor = (boolean) value; break;
            case "enableNetworkMonitor": cfg.enableNetworkMonitor = (boolean) value; break;
            case "historyLimit": cfg.historyLimit = (int) value; break;
            case "command": cfg.command = (String) value; break;
            case "stopCommand": cfg.stopCommand = (String) value; break;
            case "exitDetectionMode": cfg.exitDetectionMode = (String) value; break;
            case "gracefulStopTimeoutSeconds": cfg.gracefulStopTimeoutSeconds = (int) value; break;
            case "outputAlone": cfg.outputAlone = (boolean) value; break;
            case "outputWithTime": cfg.outputWithTime = (boolean) value; break;
            case "outputTimeFormat": cfg.outputTimeFormat = (String) value; break;
            // 敏感字段不再接受直接写入配置；请使用 setInstanceSshPassword 走隔离存储。
            case "sshPasswordHash":
                ProcessManager.LOGGER.warn("Refusing to write sshPasswordHash directly; use the SSH password command instead.");
                break;
        }
        saveToml();
    }
    static {
        load();
        verifyFailureCleaner.scheduleWithFixedDelay(Config::purgeVerifyFailures, 5, 5, TimeUnit.MINUTES);
    }
}
