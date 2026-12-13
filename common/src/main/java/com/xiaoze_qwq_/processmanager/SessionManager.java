package com.xiaoze_qwq_.processmanager;

import com.moandjiezana.toml.Toml;
import com.xiaoze_qwq_.processmanager.config.Config;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import dev.architectury.platform.Platform;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class SessionManager {
    private static final SessionManager INSTANCE = new SessionManager();
    private static final Path AUTH_FILE = Platform.getConfigFolder().resolve("pm_auth.toml");
    private static final long DEFAULT_AUTH_DURATION_MS = 24L * 60L * 60L * 1000L;
    private static final SecureRandom RNG = new SecureRandom();

    /** 已撤销 token 作为墓碑保留的时长（毫秒），到期即可从内存清除。 */
    private static final long REVOKED_TOKEN_GRACE_MS = 5000L;

    private final Map<UUID, AuthCookie> cookies = new ConcurrentHashMap<>();

    // ==================== Cookie 令牌（HMAC-SHA256） ====================
    /** token(hex) -> SessionCookie，token = HMAC(serialize(cookie)) */
    private final Map<String, SessionCookie> cookieMap = new ConcurrentHashMap<>();
    /** 已撤销的 token 墓碑表，用于拒绝已撤销 token 的再次使用；到期后清理。 */
    private final Map<String, RevokedToken> recentlyRevokedTokens = new ConcurrentHashMap<>();
    private final byte[] secret;
    private final ScheduledExecutorService revocationCleaner;
    private final ScheduledExecutorService cookieCleaner;

    private SessionManager() {
        this.secret = safeSecret();
        this.revocationCleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PM-TokenCleaner");
            t.setDaemon(true);
            return t;
        });
        this.revocationCleaner.scheduleWithFixedDelay(this::purgeRevokedTokens, 5, 5, TimeUnit.SECONDS);
        this.cookieCleaner = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "PM-CookieCleaner");
            t.setDaemon(true);
            return t;
        });
        this.cookieCleaner.scheduleWithFixedDelay(this::purgeExpiredCookies, 1, 1, TimeUnit.MINUTES);
    }

    public static SessionManager getInstance() {
        return INSTANCE;
    }

    public void load() {
        if (!Files.exists(AUTH_FILE)) return;
        try (Reader reader = new InputStreamReader(Files.newInputStream(AUTH_FILE), StandardCharsets.UTF_8)) {
            Toml toml = new Toml().read(reader);
            List<Toml> auths = toml.getTables("auth");
            if (auths == null) return;
            for (Toml t : auths) {
                String uuidStr = t.getString("uuid");
                if (uuidStr == null) continue;
                try {
                    UUID uuid = UUID.fromString(uuidStr);
                    AuthCookie cookie = new AuthCookie(
                            uuid,
                            t.getString("username", ""),
                            t.getString("ip", ""),
                            t.getLong("grantedAt", 0L),
                            t.getLong("expiresAt", 0L),
                            t.getString("uid", ""));
                    cookies.put(uuid, cookie);
                } catch (IllegalArgumentException ignored) {
                }
            }
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to load pm_auth.toml", e);
        }
    }

    private synchronized void save() {
        StringBuilder content = new StringBuilder("# PM Authentication Cookies\n\n");
        for (AuthCookie c : cookies.values()) {
            content.append("[[auth]]\n");
            content.append("uuid = \"").append(c.uuid()).append("\"\n");
            content.append("username = \"").append(escape(c.username())).append("\"\n");
            content.append("ip = \"").append(escape(c.ip())).append("\"\n");
            content.append("grantedAt = ").append(c.grantedAt()).append("\n");
            content.append("expiresAt = ").append(c.expiresAt()).append("\n");
            content.append("uid = \"").append(escape(c.uid())).append("\"\n\n");
        }
        try {
            Path parent = AUTH_FILE.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = Files.createTempFile(parent, AUTH_FILE.getFileName().toString(), ".tmp");
            try {
                Files.write(temp, content.toString().getBytes(StandardCharsets.UTF_8));
                // 授权文件含已授权玩家 UUID/用户名/IP，强制 600 限制为仅属主可读写。
                restrictPermissions600(temp);
                try {
                    Files.move(temp, AUTH_FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, AUTH_FILE, StandardCopyOption.REPLACE_EXISTING);
                }
                restrictPermissions600(AUTH_FILE);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            ProcessManager.LOGGER.error("Failed to save pm_auth.toml", e);
        }
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 将文件权限收紧为 POSIX 600（不支持 POSIX 的系统静默忽略）。 */
    private static void restrictPermissions600(Path path) {
        try {
            Files.setPosixFilePermissions(path, java.util.EnumSet.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX 文件系统：忽略
        }
    }

    /** 获取 HMAC 机密；不可用时返回空数组（令牌签发/校验据此失败关闭）。 */
    private static byte[] safeSecret() {
        try {
            byte[] k = Config.getSecretKey();
            return k == null ? new byte[0] : k;
        } catch (RuntimeException e) {
            ProcessManager.LOGGER.error("[SECURITY] Secret key unavailable; cookie tokens are disabled (fail-closed)", e);
            return new byte[0];
        }
    }

    // ==================== 授权管理 ====================

    public void grant(ServerPlayer player, long durationMs) {
        grant(player.getUUID(), player.getGameProfile().getName(), ipOf(player), durationMs, "");
    }

    public void grant(UUID uuid, String username, String ip, long durationMs, String uid) {
        long now = System.currentTimeMillis();
        cookies.put(uuid, new AuthCookie(uuid, username, ip, now, now + durationMs, uid));
        save();
    }

    public void revoke(UUID uuid) {
        cookies.remove(uuid);
        save();
    }

    public boolean isAuthorized(ServerPlayer player) {
        AuthCookie c = cookies.get(player.getUUID());
        if (c == null) return false;
        return c.expiresAt() > System.currentTimeMillis();
    }

    public boolean hasCookie(UUID uuid) {
        return cookies.containsKey(uuid);
    }

    public AuthCookie getCookie(UUID uuid) {
        return cookies.get(uuid);
    }

    public Collection<AuthCookie> listCookies() {
        return new ArrayList<>(cookies.values());
    }

    public void purgeExpired() {
        long now = System.currentTimeMillis();
        boolean changed = cookies.values().removeIf(c -> c.expiresAt() <= now);
        if (changed) save();
    }

    private static String ipOf(ServerPlayer player) {
        try {
            if (player.connection != null && player.connection.getRemoteAddress() != null) {
                return player.connection.getRemoteAddress().toString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    public static long defaultDurationMs() {
        return DEFAULT_AUTH_DURATION_MS;
    }

    // ==================== Cookie 令牌（HMAC-SHA256） ====================

    /**
     * 服务端自身地址标识，用于签发与校验 Cookie 时保持一致的 serverAddress。
     */
    public static String serverAddressOf(MinecraftServer server) {
        if (server == null) return "";
        String ip = server.getLocalIp();
        int port = server.getPort();
        if (ip == null || ip.isEmpty()) ip = "localhost";
        if (port <= 0) port = 25565;
        return ip + ":" + port;
    }

    /**
     * 签发一个新的 Cookie 令牌。
     *
     * @param deviceId 设备标识；verify 阶段服务端尚不知道客户端设备 ID 时传空字符串（表示未绑定）
     * @return 令牌及其过期时间
     */
    public GrantedCookie grantCookie(UUID uuid, String username, String serverAddress, String deviceId, long durationMs) {
        if (secret == null || secret.length == 0) {
            throw new IllegalStateException("PM secret key unavailable; refusing to issue cookie token (fail-closed)");
        }
        byte[] nonceBytes = new byte[16];
        RNG.nextBytes(nonceBytes);
        String nonce = Base64.getEncoder().encodeToString(nonceBytes);
        long now = System.currentTimeMillis();
        SessionCookie cookie = new SessionCookie(uuid, username, serverAddress, now, now + durationMs, nonce, deviceId);
        String token = computeToken(cookie);
        cookieMap.put(token, cookie);
        return new GrantedCookie(token, cookie.expiresAt());
    }

    /**
     * 校验 Cookie 令牌。校验通过返回 CookieValidation（cookie 非 null）；
     * 校验失败返回 success=false 的 CookieValidation。
     * 已撤销的令牌一律失败，不再提供换新宽限期。
     */
    public CookieValidation validateCookie(String token, String clientDeviceId, String expectedServerAddress) {
        if (secret == null || secret.length == 0) return CookieValidation.failure();
        if (token == null || token.isEmpty()) return CookieValidation.failure();
        long now = System.currentTimeMillis();
        SessionCookie cookie = cookieMap.get(token);
        if (cookie != null) {
            // 过期检查
            if (cookie.expiresAt() <= now) {
                cookieMap.remove(token);
                recentlyRevokedTokens.remove(token);
                return CookieValidation.failure();
            }
            // 设备绑定检查
            if (cookie.deviceId() == null || cookie.deviceId().isEmpty()) {
                // 未绑定设备（verify 刚签发）：用本次客户端 deviceId 完成绑定并重新签发
                if (clientDeviceId == null || clientDeviceId.isEmpty()) return CookieValidation.failure();
                cookieMap.remove(token);
                return reissue(cookie, clientDeviceId);
            }
            if (!cookie.deviceId().equals(clientDeviceId)) return CookieValidation.failure();
            // 服务器地址检查（防止跨服）
            if (expectedServerAddress != null && !expectedServerAddress.isEmpty()
                    && !expectedServerAddress.equals(cookie.serverAddress())) {
                return CookieValidation.failure();
            }
            // 首次验证通过
            return new CookieValidation(cookie, null, 0);
        }
        // 令牌不在 cookieMap：已撤销的令牌不再可用，直接失败（不留换新宽限期）。
        if (recentlyRevokedTokens.remove(token) != null) {
            return CookieValidation.failure();
        }
        return CookieValidation.failure();
    }

    private CookieValidation reissue(SessionCookie old, String deviceId) {
        long duration = Math.max(1000, old.expiresAt() - old.issuedAt());
        GrantedCookie granted = grantCookie(old.uuid(), old.username(), old.serverAddress(), deviceId, duration);
        return new CookieValidation(old, granted.token(), granted.expiresAt());
    }

    /**
     * 撤销指定令牌。撤销后该令牌立即永久失效。
     */
    public void revokeCookie(String token) {
        SessionCookie cookie = cookieMap.remove(token);
        if (cookie == null) return;
        recentlyRevokedTokens.put(token, new RevokedToken(System.currentTimeMillis(), cookie));
    }

    /**
     * 撤销某玩家名下的所有 Cookie 令牌（例如重新验证后使旧令牌失效）。
     */
    public void revokeCookiesFor(UUID uuid) {
        for (Map.Entry<String, SessionCookie> e : cookieMap.entrySet()) {
            if (e.getValue().uuid().equals(uuid)) {
                revokeCookie(e.getKey());
            }
        }
    }

    private void purgeRevokedTokens() {
        long now = System.currentTimeMillis();
        recentlyRevokedTokens.entrySet().removeIf(e -> now - e.getValue().revokedAt() > REVOKED_TOKEN_GRACE_MS);
    }

    /** 主动清理已过期的 Cookie 令牌，避免未验证的令牌长期驻留内存。 */
    private void purgeExpiredCookies() {
        long now = System.currentTimeMillis();
        boolean changed = cookieMap.entrySet().removeIf(e -> e.getValue().expiresAt() <= now);
        if (changed) {
            ProcessManager.LOGGER.debug("Purged expired cookies from cookieMap");
        }
    }

    /**
     * 撤销全部令牌与授权：用于密码被修改或清除后强制所有玩家重新验证。
     * 已签发的令牌立即失效。
     */
    public void revokeAllAuthorizations() {
        cookieMap.clear();
        recentlyRevokedTokens.clear();
        cookies.clear();
        save();
    }

    private String computeToken(SessionCookie cookie) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] hash = mac.doFinal(cookie.serialize().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 not available", e);
        }
    }

    public record AuthCookie(UUID uuid, String username, String ip, long grantedAt, long expiresAt, String uid) {
        public long remainingMs() {
            return expiresAt - System.currentTimeMillis();
        }
    }

    /** 客户端 Cookie 数据，token 为其 serialize() 结果的 HMAC-SHA256 hex 值 */
    public record SessionCookie(UUID uuid, String username, String serverAddress,
                            long issuedAt, long expiresAt, String nonce, String deviceId) {
        public static final int VERSION = 1;

        public String serialize() {
            return VERSION + "|" + uuid + "|" + username + "|" + serverAddress + "|"
                    + issuedAt + "|" + expiresAt + "|" + nonce + "|" + deviceId;
        }
    }

    /** 最近撤销的令牌条目 */
    public record RevokedToken(long revokedAt, SessionCookie cookie) {
    }

    /** Cookie 校验结果：success() 为 true 表示验证通过；needsNewToken() 表示需向客户端下发新令牌 */
    public record CookieValidation(SessionCookie cookie, String newToken, long newExpiresAt) {
        public static CookieValidation failure() {
            return new CookieValidation(null, null, 0);
        }

        public boolean success() {
            return cookie != null;
        }

        public boolean needsNewToken() {
            return newToken != null && !newToken.isEmpty();
        }
    }

    /** 已签发的 Cookie 令牌 */
    public record GrantedCookie(String token, long expiresAt) {
    }
}
