# Process Manager (Minecraft mod) 代码安全审计报告

- 审计日期: 2026-12-09
- 审计范围: /workspace 全部 Java 源码（common 49 个 + fabric 1 个 + neoforge 1 个，约 8,677 行）+ Gradle 依赖声明
- 审计方法: dfyx_code_security_review Skill 五阶段协议（侦察 → 模式匹配 → 污点追踪 → 验证 → 报告），覆盖 D1-D10 十个维度
- 项目类型: Minecraft 1.21.1 服务端 mod（Architectury 多加载器），内嵌 Apache MINA SSHD 服务端，通过 Minecraft 端口协议嗅探桥接 SSH

## 执行摘要

| 等级 | 数量 |
|------|------|
| Critical | 0 |
| High | 2 |
| Medium | 4 |
| Low | 4 |

总体风险评级: **中低**。项目整体安全设计意识较强（bcrypt/PBKDF2、HMAC 令牌、速率限制、文件权限 600、原子写、命令块禁用、日志脱敏意识）。主要问题集中在"由配置文件驱动的任意命令执行"这一设计性风险，以及扩展 jar 加载、日志泄露面等。

## 1. 项目概述

- 技术栈: Java 21, Gradle 9.2.1, Architectury 13.0.8, Apache sshd-core 3.0.0-M7, BouncyCastle 1.82, pty4j 0.12.13, favre bcrypt 0.10.2, toml4j 0.7.2
- 架构: common 源码产出 NeoForge/Fabric 两个 jar；服务端运行时包含 Minecraft 命令系统（/pm）、自定义 C2S/S2C 网络包、内嵌 SSH 服务端（127.0.0.1 随机端口）+ Netty 协议嗅探桥接、进程管理（ProcessBuilder/PtyProcessBuilder）、配置文件（config/ 下 TOML）
- 攻击面: (1) Minecraft 协议 C2S 自定义包；(2) SSH-over-MC-port 桥接入口；(3) 服务器本地配置文件与扩展文件夹（ciphers/, ssh-ext/）

## 2. 漏洞详情

### [PM-001] 配置文件驱动的任意命令执行（设计性风险） — High
- 位置: common/src/main/java/com/xiaoze_qwq_/processmanager/ProcessInstance.java:136-156,211-222
- 描述: `config.command`、`config.workingDirectory`、`config.environment`、`config.stopCommand` 直接来自 `pm_config.toml`，通过 `ProcessBuilder`/`PtyProcessBuilder` 启动。`ProcessBuilder(List<String>)` 不经过 shell，因此"命令注入"不成立，但任何能修改 config 目录下 pm_config.toml 的主体（或能诱导管理员写入配置的路径）都获得服务端主机的任意进程执行权限。配置文件本身权限 600，缓解了风险。
- 攻击场景: 恶意/被篡改的配置文件、配置目录写入权限泄露、供应链投毒的"示例配置"。
- 修复建议: 这是 mod 的核心功能，无法消除；建议 (a) 启动时在日志中输出命令指纹并提示来源文件，(b) 文档中明确 config 目录必须仅限管理员可写，(c) 可选增加配置签名或二次确认开关。

### [PM-002] 扩展文件夹任意 jar 代码加载（URLClassLoader + ServiceLoader） — High
- 位置: common/src/main/java/com/xiaoze_qwq_/processmanager/ext/ExtensionFolderLoader.java:98-171
- 描述: 服务端根目录（user.dir）下的 `ciphers/*.jar` 与 `ssh-ext/{ciphers,kex,mac,compression}/*.jar` 会被 `new URLClassLoader(...)` 加载并实例化 SPI 实现。任何能向服务器根目录写文件的主体都会在服务端以完整权限执行任意代码（静态初始化器/构造器即触发）。无签名校验、无白名单。
- 修复建议: 增加 jar 签名校验（JAR 签名验证后再加载），或在加载前打印 SHA-256 并要求管理员确认；至少在文档和日志中明确警示这两个文件夹等价于"任意代码执行目录"。

### [PM-003] 进程启动命令整行写入日志 — Medium
- 位置: ProcessInstance.java:188 `LOGGER.info("[{}] process started: {}", instanceId, String.join(" ", command))`
- 描述: 完整启动命令（可能包含内嵌密码/密钥参数，如 `java -Ddb.password=... -jar server.jar`）以明文写入服务端日志。Minecraft 日志可能被日志收集、分享或泄露。
- 修复建议: 不记录完整命令，或对疑似敏感参数（password/token/secret/key 等键名）做脱敏后再记录。

### [PM-004] `log-commands=true` 时密码进入服务器日志 — Medium
- 位置: CommandRegistry.java:197-243（verify）、245-287（set password）、706-736（ssh setpassword）、905-932（menu setpassword）
- 描述: 项目已做防御：设置密码类命令在 log-commands=true 时直接拒绝执行并告警，启动时也会告警。但 `/pm verify <password>`（玩家侧）在 log-commands=true 时仍会被 Minecraft 原生命令日志记录为明文密码（代码只发了警告，没有拦截）。这是 Minecraft 平台侧的通病，代码已尽力提示。
- 修复建议: 在 verify 路径检测到 log-commands=true 时拒绝执行并提示玩家改用其他方式；或建议玩家关闭 log-commands。

### [PM-005] Cookie 令牌 5 秒撤销宽限期内旧 token 可换新 token — Medium
- 位置: SessionManager.java:37,246-278,291-295
- 描述: `revokeCookie` 后 5 秒内，旧 token 仍可在 `validateCookie` 中换取新 token（用于平滑过渡）。若 token 在传输中被截获，攻击者可在撤销后 5 秒内换新。窗口很短，但逻辑上"已撤销"的 token 仍可用。
- 修复建议: 缩短或取消宽限期；如保留，确保撤销后立即失效于所有校验路径（当前在 cookieMap 命中分支里 revoked 检查在设备绑定之后，存在分支遗漏可能，建议统一前置）。

### [PM-006] 会话令牌明文落盘且未设置 600 权限 — Medium
- 位置: client/ClientCookieStorage.java:117-122（writeAll）、24-29
- 描述: 客户端 `pm_cookie.dat` 保存 HMAC 认证 token（Properties 明文），写入时没有调用 `setRestrictivePermissions`（仅 device id 文件设置了 600）。在多用户共享的客户端机器上，token 可被其他本地用户读取并冒充登录。
- 修复建议: 对 `pm_cookie.dat` 同样设置 POSIX 600 权限。

### [PM-007] 依赖版本为里程碑/旧版本，存在已知 CVE 风险 — Low
- 位置: common/build.gradle 等
- 描述: `org.apache.sshd:sshd-core:3.0.0-M7` 是里程碑版本（非正式版），历史上 MINA SSHD 多次出现高危 CVE（如 CVE-2024-38809 等与 SCP/命令相关的缺陷）。bcprov 1.82、toml4j 0.7.2（2019 年停更）、pty4j 0.12.13 也偏旧。
- 修复建议: 升级 sshd-core 到最新稳定版（3.x GA），并建立定期依赖 CVE 巡检（D10）。

### [PM-008] `pm_auth.toml` 手工拼接 TOML，username/ip/uid 经 escape 处理但结构脆弱 — Low
- 位置: SessionManager.java:97-129
- 描述: 手工拼接 TOML 字符串保存授权 cookie，对 `\` 和 `"` 做了转义，基本安全；但不支持换行等控制字符（username/ip 理论上不含），且一旦未来加字段容易出错。功能上无漏洞。
- 修复建议: 迁移到 toml4j 的 TomlWriter 统一序列化（项目已依赖 toml4j）。

### [PM-009] SSH 主机密钥/私钥文件权限依赖 POSIX，非 POSIX 平台（Windows）无保护 — Low
- 位置: SshServerHost.java:680-687, Config.java:126-134
- 描述: `setPosixFilePermissions` 在 Windows 上静默跳过，`pm_ssh_hostkey_ec.ser`、`pm_secret.key`、`pmpassword` 在 Windows 上为默认权限，可能被其他本地用户读取。
- 修复建议: 在 Windows 上通过 ACL API 限制为当前用户；或在文档中警示 Windows 多用户环境风险。

### [PM-010] 所有 /pm 命令入口 permission level 0，且部分只读命令存在实例 ID 枚举 — Low
- 位置: CommandRegistry.java:34; executeStatus 525-538; executeInstanceHelp 540-543
- 描述: `resolveInstance` 在 `checkPermission` 之前执行，未 verify 玩家可通过 "instance_not_found" vs "not_in_mode" 的差异枚举实例 ID/名称（executeInstanceHelp 完全不校验权限）。不泄露数据包内容，危害低。
- 修复建议: 将 resolveInstance 放到权限检查之后；给 executeInstanceHelp 增加授权校验。

### [PM-011] `/pm <instance> set ...` 子命令完全无鉴权，未授权玩家可篡改实例配置 — High
- 位置: CommandRegistry.java:85-125
- 描述: `set history` / `set exitcode` / `set autorestart` 三个分支的 lambda 直接调用 `Config.setInstanceField(...)` 并写盘，**未经 checkPermission**；`instance` 参数节点也无 `.requires()`。任何 permission level 0 玩家（无需 /pm verify）即可：把 history 改成 10000 放大内存占用、把 autoRestart 关掉破坏崩溃自恢复、篡改 exitCode。属于授权绕过 + 配置持久化篡改。对比 executeStart/Stop/Restart/Status 都调用了 checkPermission，唯独 set 分支遗漏。
- 修复建议: 三个 set 分支统一加 `if (!checkPermission(src, "pm.set")) return errorNoPermission(ctx);`，且建议锁到控制台。

### [PM-012] checkPermission 的 perm 参数形同虚设，权限语义退化为"是否 verify 过" — Medium
- 位置: CommandRegistry.java:190-195
- 描述: `checkPermission(src, perm)` 完全忽略 perm，恒返回 `SessionManager.isAuthorized(player)`。所有调用点传入的 "pm.reload"/"pm.start"/"pm.ssh"/"pm.hash" 等均为摆设。一旦 verify，即拥有全部实例启停、reload、SSH 配置查看等权限，无法做细粒度授权；且该签名会误导后续维护者以为已实现权限位。
- 修复建议: 要么实现 `isAuthorized(player, perm)` 细粒度位；要么删除 perm 参数并注释明确"授权即全权"语义。

## 3. 正面发现（做得好的安全控制）

- 密码存储: bcrypt cost 12 / PBKDF2-HMAC-SHA512 120k 迭代，`MessageDigest.isEqual` 常量时间比较（Pbkdf2PasswordCipher.java:49）
- 会话 token: HMAC-SHA256 签名 + 服务端留存校验 + 设备绑定 + 跨服地址校验 + 64 字节 SecureRandom 密钥且文件 600（SessionManager.java, Config.java:84-108）
- 暴力破解防护: verify 5 次失败锁定 60 秒；SSH 侧 SshGuard 有令牌桶（6/分钟）、5 次失败锁 30 分钟、会话/桥接并发上限、bcrypt 并发信号量（SshGuard.java）
- SSH 服务端加固: 仅监听 127.0.0.1、拒绝转发/子系统/exec、仅交互式控制台、MAX_AUTH_REQUESTS=10、认证超时 30s、空闲 10 分钟断开（SshServerHost.java）
- 不明用户名/菜单未启用时仍消耗一次哈希计算防时序探测（dummyHash，SshServerHost.java:651-660）
- 实例 ID 强制纯数字（Config.java 加载时校验 `id.matches("\\d+")`），阻断了 id 拼接进 `.ssh/<id>.pub` 路径的路径穿越
- 敏感文件统一 600/目录 700、原子写（临时文件 + ATOMIC_MOVE）
- 设置密码类命令禁止命令方块执行、log-commands=true 时拒绝并告警
- 修改密码后强制撤销全部授权与 token（ProcessManager.applyPasswordChange）

## 4. 修复优先级

- P0（立即）: PM-011 set 子命令无鉴权（授权绕过，立即可被未授权玩家利用）
- P1（短期）: PM-002 扩展 jar 签名校验；PM-006 cookie 文件 600；PM-004 verify 在 log-commands=true 时拦截；PM-003 命令日志脱敏
- P2（中期）: PM-012 checkPermission 权限位落地或移除参数；PM-007 依赖升级（sshd GA 版）；PM-005 撤销宽限期收紧
- P3（长期）: PM-008 TOML 序列化统一；PM-009 Windows ACL；PM-010 授权检查前置

## 5. CommandRegistry 人工复核裁决（严格模式）

对人工审查报告中若干"需核对"项，经源码核对后裁决如下（避免误报入报告）：

- 「改主密码后未全量 revoke cookie」：**误报**。ProcessManager.applyPasswordChange() 调用 revokeAllAuthorizations()，清空 cookieMap/recentlyRevokedTokens/cookies（ProcessManager.java:151-153, SessionManager.java:326-331）。
- 「executeAuthGrantUuid 未生成 cookie 致离线授权无效」：**误报**。isAuthorized 查 cookies(UUID→AuthCookie)，grant() 已写入，离线授权有效（SessionManager.java:137-152）。
- 「set 子命令仅落盘不同步内存」：**误报**。setInstanceField 操作的是 instances.get(id)，与 ProcessInstance.config 为同一对象引用（InstanceManager.java:19, Config.java:911）。
- 「executeRestart 同步阻塞主线程」：**误报**。ProcessInstance.restart() 内部已是 CompletableFuture.runAsync(..., scheduler)，调用即返回（ProcessInstance.java:560-573）。
- 经核对**属实**的项：checkPermission perm 参数未使用（PM-012）、verify 密码无 log-commands 拦截（PM-004）、set 子命令缺鉴权（PM-011，人工报告仅指出"敏感度不一致"，实为完全无鉴权）、parseDuration 溢出/静默回退、实例名与 literal 冲突、resolveInstance 先于权限检查（PM-010）。

## 6. 逐文件严格审查（46 个 Java 文件全覆盖）

对 `common`(40 主 + 4 测试) + `fabric`(1) + `neoforge`(1) 共 46 个 Java 文件逐一审查，除前述 PM-001..PM-012 外，本轮新增发现并修复：

### [PM-013] PTY 原始输出行缓冲无界 → OOM DoS — 已修复
- 位置: ProcessInstance.java readRawOutputLoop
- 描述: `lineBuf` 为无界 ByteArrayOutputStream，被托管进程输出超长无换行行会持续增长直到内存耗尽。
- 修复: 增加 `MAX_RAW_LINE_BYTES=64KB` 上限，超限强制切分切分落环。

### [PM-014] 协议嗅探预桥接队列无界 → 内存耗尽 — 已修复
- 位置: ProtocolSniffHandler.java forwardToSsh
- 描述: 桥接建立前 `pendingToSsh` 无界；对端在桥接建立前灌数据可撑大队列。
- 修复: 上限 `MAX_PENDING_CHUNKS=64`，超限释放并断开。

### [PM-015] 按实例名解析后仍用原始输入调 Config（功能缺陷） — 已修复
- 位置: CommandRegistry.java 全部 SSH / set 处理器
- 描述: `resolveInstance` 支持按名称解析，但随后 `Config.*(id)` / `SshServerHost.*(id)` 仍用用户原始输入；而 `instances` 以数字 id 为键，按名操作 SSH/set 会静默失败或命中错误键。
- 修复: 解析后统一用 `inst.getId()`（iid）。

### 低危 / 已清理（非漏洞）
- `isLogCommandsEnabled` 依赖进程 CWD 的 `server.properties`，CWD 非服务器根目录时 fail-open（纵深防御弱点，改动面大暂记）。
- `executeStatusOverview` 控制台分支逐行 sendSuccess 会刷屏（可用性）。
- `Config.getRegisteredHashAlgorithms` 过时注释、`RESERVED_COMMAND_NAMES` 残留 "ext" —— 已随 jar 加载删除一并清理。

## 7. 说明

本报告基于静态白盒审计，未做动态 POC 验证（sshd 3.0.0-M7 为里程碑版，建议结合实际运行环境复测）。审计依据为 dfyx_code_security_review Skill（五阶段协议、D1-D10 维度、防幻觉要求：所有结论均有代码位置支撑）。第二轮严格模式复核纠正了首轮的若干遗漏与人工审查中的 4 条误报；第三轮逐文件审查新增 PM-013/014/015 并修复。所有改动经 GitHub Actions（Compile/Test/Fabric/NeoForge）验证通过。

## 8. 文件完整性监控（FIM）模块安全设计评审

新增通用、配置驱动的 `IntegrityMonitor`（`common/.../integrity/IntegrityMonitor.java`），并对抗已知威胁模型做如下加固：

| 威胁 | 缓解措施 | 代码位置 |
|------|---------|---------|
| 基线伪造（同改文件+基线） | 基线用 HMAC-SHA256 签名；密钥由全局机密派生且存放于工作目录之外，改基线即签名失效 | `sign` / `readAndVerifyBaseline` |
| 配置篡改绕过 | 将 mode+patterns 快照哈希写入签名基线，配置变更即 `CONFIG_CHANGED` 拦截 | `settingsHash` / `doVerifyOrInitialize` |
| 失败放行 | 扫描/权限/基线损坏/签名失败/超时一律 `blocked`（fail-closed） | `verifyOrInitialize` 的 catch 分支 |
| 启动 TOCTOU / 门闩 | 校验在 `startInternal` 拉进程前同步完成；扫描在独立 `PM-Integrity-Scan` 线程，主线程 `future.get(timeout)` 阻塞等待，超时即拦截；自动启动一律走实例调度线程不阻塞主线程 | `runIntegrityGate` / `InstanceManager` |
| 符号链接/路径逃逸 | 扫描不 FOLLOW_LINKS、跳过符号链接、`toRealPath` 后校验仍在工作目录内、拒绝非普通文件、相对路径拒绝 `..` | `scanProtectedFiles` / `isInsideRoot` / `toRelativePosix` |
| 黑名单漏保护 | 提供 include 白名单模式；exclude 为默认放行的语义风险已在配置层明确 | `Settings.includeMode` |
| 资源耗尽 DoS | 限制文件数、单文件大小、总字节数、单次超时；流式哈希 | 构造参数 / `scanProtectedFiles` |
| trust 误操作/滥用 | console-only + 两步确认（trust → trust confirm）+ 审计日志；运行中禁止刷新 | `executeIntegrityTrust*` |
| 基线可被改写 | 基线写入后设只读 POSIX 权限；原子替换 | `restrictReadOnly` / `writeBaseline` |

已知残余风险（威胁模型边界）：与进程同权限且可改写工作目录与配置的攻击者，仍可在“信任刷新”窗口或通过修改配置后走 trust 流程绕过；FIM 需配合 OS 权限、只读挂载与外部审计使用。代码中不含任何具体业务文件名/后缀，保护范围完全由配置模式决定。

验证：GitHub Actions（Compile/Test/Fabric/NeoForge）全部通过。

## 9. 密码内存卫生 / TOCTOU / 后量子与双产物（v1.0.20）

| 威胁 | 缓解措施 | 代码位置 |
|------|---------|---------|
| 密码明文长期驻留内存（String 不可变） | 主密码、实例 SSH 密码、菜单密码的哈希/校验改用 `char[]`，使用后 `SecureChars.wipe` 清零；接口 `PasswordCipher.hash/verify` 均接收 `char[]` | `crypto/SecureChars.java`、`crypto/PasswordCipher*.java` |
| `SecretStore` check-then-use（TOCTOU） | 读取优先走 `SecureDirectoryStream`：同一次目录句柄内校验 600 权限并以 `NOFOLLOW_LINKS` 打开通道读取；不支持该 API 时回退普通校验读取 | `secret/SecretStore.java#readViaSecureDirectory` |
| 原始配置损坏导致静默丢弃 | 加载失败先把 `pm_config.toml` 备份为 `.bak`（重名追加时间戳），再写默认配置覆盖 | `config/Config.java#backupBrokenConfig` |
| 弱/缺失算法 | Full 产物启用 Argon2id（默认）与后量子 ML-KEM-1024/ML-DSA-65；Lite 静默回退 bcrypt/pbkdf2 | `crypto/Argon2PasswordCipher.java`、`crypto/pq/*` |

已知残余风险：
- 命令解析器（Brigadier）与 TOML 解析产生的密码 `String` 属于第三方 API 边界，无法擦除，属已知残留风险；内部流转路径已全部改为 `char[]`。
- 在不支持 `SecureDirectoryStream` 的平台（如部分 Windows 文件系统），`SecretStore` 只能“先 stat 再 open”，理论存在极短竞态窗口，属 Java 跨平台通病（缺少 openat 语义）。
- 后量子与 Argon2 依赖 BouncyCastle，仅在 Full 产物可用；Lite 产物完全静默回退，不提示。

验证：本地 JDK 21 编译/测试通过；Full/Lite 双产物分别构建成功；Full 产物经反射在重定位包名下 Argon2/ML-KEM/ML-DSA 往返自检通过，Lite 产物静默返回不可用。

## 10. 审计修复（v1.0.21，dfyx_code_security_review）

| 编号 | 级别 | 问题 | 修复 | 代码位置 |
|------|------|------|------|---------|
| H1 | High | 密钥不可用时返回空密钥，HMAC/完整性可用公开空密钥伪造（fail-open） | `getSecretKey()` 为空即抛错；令牌签发/校验、完整性门闩、基线刷新全部失败关闭 | `config/Config.java#getSecretKey`、`SessionManager`、`ProcessInstance#integrityKey` |
| H2 | High | `privilegedDropUser` 参与命令拼接可致注入 | 强制用户名白名单 `^[A-Za-z0-9_][A-Za-z0-9_.-]{0,31}$` 且非 root，统一在评估/探测/确认处校验 | `security/PrivilegeGuard.java#isValidUser` |
| M1 | Medium | `pm_auth.toml` 未设 600，可被本机其他用户读取 | 写入与 move 后强制 POSIX 600 | `SessionManager#restrictPermissions600` |
| M3 | Medium | `/pm <instance>` 帮助与补全可枚举实例 | 帮助与 suggests 增加 `requireAuthorized` | `CommandRegistry` |
| M2 | Medium | 依赖供应链（sshd 3.0.0-M7 里程碑版等） | 新增 Dependabot 依赖安全告警，不擅自升级 sshd | `.github/dependabot.yml` |
| L1 | Low | `.bak` 备份权限 | 备份文件设 600 | `Config#backupBrokenConfig` |
| L2 | Low | 每次评估都 spawn `which` | 命令可用性缓存 | `PrivilegeGuard#hasCommand` |
| L3 | Low | 完整性扫描用无界 cached 线程池 | 有界线程池（饱和即失败关闭） | `IntegrityMonitor#SCAN_EXECUTOR` |
| L4 | Low | 每令牌 new SecureRandom | 复用单例 RNG | `SessionManager` |

验证：本地 JDK 21 编译、全部单测（含新增 PrivilegeGuardTest）、Fabric/NeoForge 双产物构建通过；Full/Lite 的 BC 拆分保持不变。
