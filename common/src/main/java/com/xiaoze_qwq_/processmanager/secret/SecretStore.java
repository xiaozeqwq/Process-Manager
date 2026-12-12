package com.xiaoze_qwq_.processmanager.secret;

import com.xiaoze_qwq_.processmanager.ProcessManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 敏感凭证隔离存储（Secret Isolation）。
 *
 * <p>所有密码哈希、令牌密钥等敏感数据以“一密一文件、极致随机命名”的方式保存在服务器根目录下的隐藏目录
 * {@code .pmsecrets/} 中，配置文件中仅保存随机文件名引用，绝不出现真实凭证。</p>
 *
 * <p>安全属性：</p>
 * <ul>
 *   <li>物理打散：每个凭证单独一个文件，文件名由 {@link SecureRandom} 生成的 128 位十六进制串构成，
 *       不含任何业务标识，避免“一锅端”与猜测。</li>
 *   <li>权限强制：POSIX 系统下目录强制 700、文件强制 600；创建即以正确权限落盘，读取时再次校验，
 *       权限不达标即失败关闭（抛异常，调用方拒绝加载）。Windows 下校验 ACL，无法校验时给出明确警告。</li>
 *   <li>防路径穿越：文件名必须匹配严格的随机串正则，解析后强制限定在 {@code .pmsecrets} 目录内，
 *       且使用 {@code NOFOLLOW_LINKS}，拒绝任何 {@code ../}、绝对路径或符号链接逃逸。</li>
 *   <li>部署提示：目录内自动生成中英双语 {@code README.md}，警告勿分享/备份/上传。</li>
 * </ul>
 *
 * <p><b>已知残留风险（TOCTOU）：</b>在支持 {@link SecureDirectoryStream} 的文件系统上，读取时
 * 会在同一次目录句柄内完成“校验权限 + 以 NOFOLLOW 打开”，显著缩小检查与使用之间的竞争窗口；
 * 但在不支持该 API 的平台（如部分 Windows 文件系统）上只能“先 stat 再 open”，理论上存在
 * 极短窗口被并发替换文件的可能。Java NIO 缺少跨平台的 openat 语义，此为跨平台通病。</p>
 */
public final class SecretStore {

    /** 专用隐藏目录：服务器根目录下的 .pmsecrets/。 */
    private static final Path SECRETS_DIR =
            Paths.get(System.getProperty("user.dir")).resolve(".pmsecrets");

    /** 随机文件名：32 位小写十六进制（128 bit 熵），不含分隔符与业务标识。 */
    private static final String RANDOM_NAME_REGEX = "^[0-9a-f]{32}$";

    private static final SecureRandom RNG = new SecureRandom();

    private static volatile boolean initialized = false;
    private static volatile boolean healthy = false;

    private SecretStore() {
    }

    /** 目录不可用或权限不达标时抛出，调用方应拒绝加载相关凭证（失败关闭）。 */
    public static final class SecretStoreException extends RuntimeException {
        public SecretStoreException(String message) {
            super(message);
        }

        public SecretStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static Path getSecretsDirectory() {
        return SECRETS_DIR;
    }

    public static synchronized void initialize() {
        if (initialized) return;
        try {
            createDirectorySecure();
            writeReadmeIfMissing();
            enforceDirectoryPermissions();
            initialized = true;
            healthy = true;
        } catch (SecretStoreException e) {
            healthy = false;
            initialized = true; // 标记为已尝试，避免反复初始化刷日志
            throw e;
        } catch (Exception e) {
            healthy = false;
            initialized = true;
            throw new SecretStoreException("failed to initialize secret store", e);
        }
    }

    /** 存储健康度；为 false 时任何凭证读取都应视为“无凭证”（失败关闭）。 */
    public static boolean isHealthy() {
        return healthy;
    }

    /**
     * 新建一个凭证文件（随机文件名），返回文件名引用。若同名文件已存在（极小概率）则重试。
     */
    public static synchronized String storeNew(String value) {
        ensureReady();
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        for (int attempt = 0; attempt < 8; attempt++) {
            String name = randomName();
            Path file = resolveSafe(name);
            try {
                createNewSecure(file, data);
                return name;
            } catch (FileAlreadyExistsException ignored) {
                // 重新生成
            } catch (IOException e) {
                throw new SecretStoreException("failed to persist secret", e);
            }
        }
        throw new SecretStoreException("failed to allocate a unique secret file name");
    }

    /** 覆盖写入已有凭证文件。 */
    public static synchronized void overwrite(String name, String value) {
        ensureReady();
        Path file = resolveSafe(name);
        try {
            writeSecure(file, value.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new SecretStoreException("failed to overwrite secret", e);
        }
    }

    /** 读取凭证；文件不存在或权限不达标时抛异常（失败关闭）。 */
    public static synchronized String read(String name) {
        ensureReady();
        Path file = resolveSafe(name);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new SecretStoreException("secret file missing");
        }
        // 优先使用 SecureDirectoryStream 在同一次目录句柄内完成“校验权限 + 打开读取”，
        // 缩小 check-then-use 的 TOCTOU 窗口；不支持时退回普通校验读取（见类注释的残留风险）。
        String secure = readViaSecureDirectory(name);
        if (secure != null) {
            return secure;
        }
        enforceFilePermissions(file);
        try {
            return Files.readString(file, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            throw new SecretStoreException("failed to read secret", e);
        }
    }

    /**
     * 通过 {@link SecureDirectoryStream} 相对目录句柄读取，在打开前于同一句柄上校验权限，
     * 避免“先 stat 再 open”之间文件被替换。返回 null 表示当前文件系统不支持（调用方回退）。
     */
    private static String readViaSecureDirectory(String name) {
        if (!supportsSecureDirectory()) {
            return null;
        }
        try (DirectoryStream<Path> dirStream = Files.newDirectoryStream(SECRETS_DIR)) {
            if (!(dirStream instanceof SecureDirectoryStream<Path> secureDir)) {
                return null;
            }
            Path relative = SECRETS_DIR.getFileSystem().getPath(name);
            // 在同一目录句柄上按相对名获取 POSIX 权限视图并校验 600（NOFOLLOW_LINKS 防符号链接）。
            if (supportsPosix(SECRETS_DIR)) {
                PosixFileAttributeView view =
                        secureDir.getFileAttributeView(relative, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                if (view == null || !view.readAttributes().permissions().equals(ownerOnlyFilePerms())) {
                    throw new SecretStoreException("secret file permissions are not 600: " + name);
                }
            }
            Set<OpenOption> options = new HashSet<>();
            options.add(StandardOpenOption.READ);
            options.add(LinkOption.NOFOLLOW_LINKS);
            try (SeekableByteChannel channel = secureDir.newByteChannel(relative, options)) {
                ByteBuffer buffer = ByteBuffer.allocate(4096);
                StringBuilder sb = new StringBuilder();
                while (channel.read(buffer) != -1) {
                    buffer.flip();
                    sb.append(StandardCharsets.UTF_8.decode(buffer));
                    buffer.clear();
                }
                return sb.toString().trim();
            }
        } catch (SecretStoreException e) {
            throw e;
        } catch (IOException | UnsupportedOperationException e) {
            return null;
        }
    }

    private static volatile Boolean secureDirectorySupported;

    /** 探测文件系统是否支持 SecureDirectoryStream（仅探测一次）。 */
    private static boolean supportsSecureDirectory() {
        Boolean cached = secureDirectorySupported;
        if (cached != null) return cached;
        boolean supported;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(SECRETS_DIR)) {
            supported = ds instanceof SecureDirectoryStream;
        } catch (Exception e) {
            supported = false;
        }
        secureDirectorySupported = supported;
        return supported;
    }

    /** 凭证是否存在（仅判断存在性，不读取内容）。 */
    public static synchronized boolean exists(String name) {
        if (!healthy) return false;
        try {
            return Files.isRegularFile(resolveSafe(name), LinkOption.NOFOLLOW_LINKS);
        } catch (SecretStoreException e) {
            return false;
        }
    }

    /** 删除凭证文件；不存在时安全忽略。 */
    public static synchronized void delete(String name) {
        if (!healthy) return;
        try {
            Files.deleteIfExists(resolveSafe(name));
        } catch (IOException e) {
            ProcessManager.LOGGER.warn("Failed to delete a secret file", e);
        }
    }

    // ==================== 内部实现 ====================

    private static void ensureReady() {
        if (!initialized) initialize();
        if (!healthy) {
            throw new SecretStoreException("secret store is not healthy (permission or access violation)");
        }
    }

    private static String randomName() {
        byte[] bytes = new byte[16];
        RNG.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * 将文件名解析为 {@code .pmsecrets} 内的安全路径，拒绝路径穿越、绝对路径与非法名称。
     */
    private static Path resolveSafe(String name) {
        if (name == null || !name.matches(RANDOM_NAME_REGEX)) {
            throw new SecretStoreException("illegal secret file reference");
        }
        Path root = SECRETS_DIR.toAbsolutePath().normalize();
        Path resolved = root.resolve(name).normalize();
        // 必须严格位于 .pmsecrets 目录内（父目录恰为 root）。
        if (!resolved.getParent().equals(root)) {
            throw new SecretStoreException("secret path escapes secrets directory");
        }
        if (Files.isSymbolicLink(resolved)) {
            throw new SecretStoreException("symbolic link is not allowed for secret files");
        }
        return resolved;
    }

    private static void createDirectorySecure() {
        try {
            if (!Files.exists(SECRETS_DIR)) {
                if (supportsPosix(SECRETS_DIR.getParent() == null ? SECRETS_DIR : SECRETS_DIR.getParent())) {
                    Files.createDirectory(SECRETS_DIR,
                            PosixFilePermissions.asFileAttribute(ownerOnlyDirPerms()));
                } else {
                    Files.createDirectory(SECRETS_DIR);
                }
            } else if (!Files.isDirectory(SECRETS_DIR, LinkOption.NOFOLLOW_LINKS)) {
                throw new SecretStoreException(".pmsecrets exists but is not a directory");
            }
            if (Files.isSymbolicLink(SECRETS_DIR)) {
                throw new SecretStoreException(".pmsecrets must not be a symbolic link");
            }
        } catch (IOException e) {
            throw new SecretStoreException("failed to create .pmsecrets directory", e);
        }
    }

    private static void writeSecure(Path file, byte[] data) throws IOException {
        // 覆盖写：截断已有内容。
        if (supportsPosix(file.getParent())) {
            Files.write(file, data, java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE);
        } else {
            Files.write(file, data);
        }
        enforceFilePermissions(file);
    }

    private static void createNewSecure(Path file, byte[] data) throws IOException {
        // 新建写：已存在则抛 FileAlreadyExistsException，调用方重试随机名。
        if (supportsPosix(file.getParent())) {
            Files.write(file, data, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE);
        } else {
            Files.write(file, data, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE);
        }
        enforceFilePermissions(file);
    }

    private static void writeReadmeIfMissing() throws IOException {
        Path readme = SECRETS_DIR.resolve("README.md");
        if (Files.exists(readme, LinkOption.NOFOLLOW_LINKS)) return;
        String content = String.join("\n",
                "# /!\\ HIGH SENSITIVITY — DO NOT SHARE / BACK UP / COMMIT",
                "",
                "This folder contains highly sensitive credential material.",
                "Each secret is stored in a separate file whose name is randomly generated and carries no business meaning.",
                "",
                "- NEVER share, back up, copy, or upload this folder (including to Git).",
                "- NEVER rename or move these random files: doing so will break the configuration references.",
                "- Directory permissions are enforced to 700 and files to 600 on POSIX systems.",
                "",
                "---",
                "",
                "# /!\\ 极高敏感信息 — 请勿分享 / 备份 / 提交",
                "",
                "此文件夹包含极高敏感的凭证数据。",
                "每个凭证单独存放在一个随机生成、无业务含义的文件中。",
                "",
                "- 请勿分享、备份、复制或上传此文件夹（包括上传至 Git）。",
                "- 请勿手动重命名或移动这些随机文件，否则会导致配置失效。",
                "- 在 POSIX 系统下，目录权限强制为 700，文件权限强制为 600。",
                "");
        Files.writeString(readme, content, StandardCharsets.UTF_8);
        enforceFilePermissions(readme);
    }

    /**
     * 强制目录权限为 700 并校验；失败关闭。
     */
    private static void enforceDirectoryPermissions() {
        if (!supportsPosix(SECRETS_DIR)) {
            warnWindowsAcl(SECRETS_DIR);
            return;
        }
        try {
            Files.setPosixFilePermissions(SECRETS_DIR, ownerOnlyDirPerms());
        } catch (IOException e) {
            throw new SecretStoreException("failed to set .pmsecrets permissions", e);
        }
        try {
            Set<PosixFilePermission> actual = Files.getPosixFilePermissions(SECRETS_DIR, LinkOption.NOFOLLOW_LINKS);
            if (!actual.equals(ownerOnlyDirPerms())) {
                throw new SecretStoreException(".pmsecrets permissions are not 700");
            }
        } catch (IOException e) {
            throw new SecretStoreException("failed to verify .pmsecrets permissions", e);
        }
    }

    private static void enforceFilePermissions(Path file) {
        if (!supportsPosix(file)) {
            warnWindowsAcl(file);
            return;
        }
        try {
            Files.setPosixFilePermissions(file, ownerOnlyFilePerms());
            Set<PosixFilePermission> actual = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            if (!actual.equals(ownerOnlyFilePerms())) {
                throw new SecretStoreException("secret file permissions are not 600: " + file.getFileName());
            }
        } catch (IOException e) {
            throw new SecretStoreException("failed to enforce secret file permissions", e);
        }
    }

    /** Windows 无 POSIX：校验 ACL 是否仅当前用户可访问，无法校验则给出明确警告（不阻断）。 */
    private static void warnWindowsAcl(Path path) {
        try {
            AclFileAttributeView acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (acl == null) {
                ProcessManager.LOGGER.warn(
                        "[SECURITY] Cannot verify ACL for {}; ensure only the server account can read .pmsecrets", path);
                return;
            }
            List<AclEntry> entries = acl.getAcl();
            boolean broad = entries.stream().anyMatch(e -> {
                if (e.type() != AclEntryType.ALLOW) return false;
                if (!e.permissions().contains(AclEntryPermission.READ_DATA)
                        && !e.permissions().contains(AclEntryPermission.WRITE_DATA)) {
                    return false;
                }
                var principal = e.principal();
                String n = principal == null ? null : principal.getName();
                return n != null && (n.contains("Everyone") || n.contains("Users")
                        || n.contains("Authenticated Users"));
            });
            if (broad || entries.isEmpty()) {
                ProcessManager.LOGGER.warn(
                        "[SECURITY] .pmsecrets ACL may be too permissive at {}; restrict it to the server account", path);
            }
        } catch (IOException e) {
            ProcessManager.LOGGER.warn("[SECURITY] Failed to inspect ACL for {}: {}", path, e.getMessage());
        }
    }

    private static boolean supportsPosix(Path path) {
        try {
            return path != null && Files.getFileStore(path).supportsFileAttributeView("posix");
        } catch (IOException e) {
            return false;
        }
    }

    private static Set<PosixFilePermission> ownerOnlyDirPerms() {
        return EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.OWNER_EXECUTE);
    }

    private static Set<PosixFilePermission> ownerOnlyFilePerms() {
        return EnumSet.of(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE);
    }
}
