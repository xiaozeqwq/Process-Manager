---
name: ssh-ext-ciphers
description: 为 Process Manager 模组开发 SSH 会话加密算法（Ciphers）自定义模块 jar 的完整规范。模块 jar 放入服务器根目录 ssh-ext/ciphers/ 子文件夹即可被自动加载，自定义算法名会写入内嵌 sshd 3.0.0 的 cipher factory 列表开头。
---

# Process Manager SSH Ciphers 自定义模块开发规范

本规范面向要为 Process Manager（下称 PM）新增/调整 SSH 会话加密算法（Ciphers）的开发者或 AI。
PM 内嵌 Apache MINA sshd 3.0.0 服务端，自 3.0.0 起 cipher factory 列表可在服务启动前整体替换，
因此自定义算法名会**真正参与 SSH 协商**（置于列表开头，优先级最高），而不再只是日志展示。

## 一、系统工作原理

- 接口：`com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`，由 PM 主模组 jar 在运行时提供。
- 加载：PM 启动时扫描服务端根目录下的 `ssh-ext/ciphers/` 文件夹，对其中每个 jar 创建独立的
  `URLClassLoader`，读取 jar 内的
  `META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer` SPI 声明并实例化。
- 应用：PM 在内嵌 SSH 服务启动前，把所有自定义器贡献的 `cipherAlgorithms()` 名称按 jar 名字典序合并，
  逐个在 sshd 3.0.0 的 `BuiltinCiphers` 枚举中按名称（忽略大小写）解析为 factory，
  置于 `sshd.setCipherFactories(...)` 列表开头，其后追加 sshd 默认列表。
  无法解析的名称会被跳过并记录 WARN，不影响其余算法与服务启动。
- 兄弟文件夹：同一 `SshTransportCustomizer` 接口也被 `ssh-ext/kex/`（KEX）、`ssh-ext/mac/`（MAC）、
  `ssh-ext/compression/`（Compression）三个子文件夹使用，分别对应 `kexAlgorithms()`、
  `macAlgorithms()`、`compressionAlgorithms()`。各子文件夹的开发规范见对应的
  `skills/ssh-ext-kex/SKILL.md`、`skills/ssh-ext-mac/SKILL.md`、`skills/ssh-ext-compression/SKILL.md`。

## 二、接口契约（必须严格遵守）

```java
package com.xiaoze_qwq_.processmanager.ssh;

public interface SshTransportCustomizer {
    String id();                                        // 唯一标识，用于日志与去重
    default List<String> kexAlgorithms() { return List.of(); }
    default List<String> cipherAlgorithms() { return List.of(); }       // 本模块关注此项
    default List<String> macAlgorithms() { return List.of(); }
    default List<String> compressionAlgorithms() { return List.of(); }
    default List<String> signatureAlgorithms() { return List.of(); }
    default HostKeySpec hostKey() { return null; }
}
```

Ciphers 模块只需要覆盖 `id()` 与 `cipherAlgorithms()`，其余保持默认。

## 三、可用的算法名（sshd 3.0.0 内置）

算法名必须与 `BuiltinCiphers` 的 `getName()` 完全一致（比较忽略大小写）：

| 名称 | 说明 |
|---|---|
| `chacha20-poly1305@openssh.com` | ChaCha20-Poly1305 AEAD（服务端默认首选） |
| `aes128-ctr` / `aes192-ctr` / `aes256-ctr` | AES CTR 模式 |
| `aes128-gcm@openssh.com` / `aes256-gcm@openssh.com` | AES GCM AEAD |
| `aes128-cbc` / `aes192-cbc` / `aes256-cbc` | AES CBC（已不推荐，默认列表不含） |
| `3des-cbc`、`arcfour128`、`arcfour256`、`blowfish-cbc` | 弱算法，仅供兼容，生产环境禁止启用 |
| `none` | 不加密，仅限测试，生产环境禁止 |

服务端默认 cipher 顺序（`ServerBuilder.DEFAULT_SERVER_CIPHERS_PREFERENCE`）：
`chacha20-poly1305@openssh.com`, `aes128-ctr`, `aes192-ctr`, `aes256-ctr`,
`aes128-gcm@openssh.com`, `aes256-gcm@openssh.com`。

## 四、项目模板

纯 Java 21 项目即可，无需 Architectury Loom：

```
pm-ssh-ciphers-aesgcm-only/
├── build.gradle
├── settings.gradle
└── src/main/
    ├── java/com/example/pmssh/AesGcmOnlyCiphers.java
    └── resources/
        └── META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer
```

`build.gradle`（编译期依赖 PM 主模组 fat jar，运行时由 PM 提供接口，禁止打进产物）：

```gradle
plugins { id 'java' }

group = 'com.example'
version = '1.0.0'

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
}

repositories { mavenCentral() }

dependencies {
    compileOnly files('libs/processmanager-1.0.16.jar')
}
```

实现类示例：

```java
package com.example.pmssh;

import com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;

import java.util.List;

/** 只启用 AES-GCM 系列 cipher，并把 aes256-gcm 提到协商首位。 */
public final class AesGcmOnlyCiphers implements SshTransportCustomizer {
    @Override public String id() { return "aesgcm-only"; }

    @Override public List<String> cipherAlgorithms() {
        return List.of("aes256-gcm@openssh.com", "aes128-gcm@openssh.com");
    }
}
```

SPI 声明文件内容（文件名必须是接口全限定名）：

```
com.example.pmssh.AesGcmOnlyCiphers
```

## 五、打包红线（必须遵守）

1. **零依赖 Minecraft**：禁止引用 `net.minecraft.*`、`dev.architectury.*`、fabric-loader / neoforge 类。
2. **绝对禁止打包**：`org.apache.sshd`、`org.bouncycastle`、`com.sun.jna`、`com.pty4j`、
   `net.i2p.crypto.eddsa`、`com.xiaoze_qwq_.processmanager` 接口类本身。
   PM 主模组已将 sshd 与 Bouncy Castle 重定位到 `com.xiaoze_qwq_.processmanager.shadow.*`，
   模块 jar 里重复携带这些包会导致类冲突或 `UnsatisfiedLinkError`。
3. 模块自身需要的第三方库必须 shadow 重定位到本模块私有包。
4. 产出后必须 `unzip -l` 自检：包根目录不得出现 `org/apache/sshd`、`org/bouncycastle`、
   `com/sun/jna`、`com/xiaoze_qwq_/processmanager`。

## 六、安装与验证清单（置于服务器根目录）

1. 将模块 jar 放入服务器根目录下的 `ssh-ext/ciphers/` 文件夹（如不存在则创建）。
2. 启动服务端，启动日志应出现：`PM-Ext loaded transport customizer '<id>' from <jar名>`，
   以及 `PM-Ext applied cipher algorithm: <算法名>`。
3. 控制台执行 `/pm ext list`，确认该 jar 出现在 `ssh-ext/ciphers` 下且状态为 SUCCESS，
   cipher 列表包含自定义算法名。
4. 用 OpenSSH 客户端连接：`ssh -p <mc端口> -c aes256-gcm@openssh.com <实例>@<host>` 应成功；
   `ssh -v` 输出的 `kex: cipher:` 行应显示实际协商到的算法。
5. 故意使用一个不存在的算法名放入模块（如 `aes999-gcm`），重启后日志应出现
   `PM-Ext unknown cipher algorithm '...' ignored`，且 SSH 仍可正常连接。
6. 删除 `ssh-ext/ciphers/` 下的 jar 并重启，`/pm ext list` 应显示使用 sshd 3.0.0 内置默认。

## 七、安全红线

- 生产环境禁止启用 `none`、`arcfour*`、`3des-cbc`、`blowfish-cbc` 及 CBC 模式算法。
- 不要在模块中记录任何会话密钥、明文或日志化协商内容。
- `id()` 必须稳定且唯一；多个 jar 提供相同 id 时只有按 jar 名字典序第一个生效。
