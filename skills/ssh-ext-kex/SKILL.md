---
name: ssh-ext-kex
description: 为 Process Manager 模组开发 SSH 密钥交换算法（KEX）自定义模块 jar 的完整规范。模块 jar 放入服务器根目录 ssh-ext/kex/ 子文件夹即可被自动加载，自定义 KEX 算法名会写入内嵌 sshd 3.0.0 的 key exchange factory 列表开头，支持后量子混合 KEX。
---

# Process Manager SSH KEX 自定义模块开发规范

本规范面向要为 Process Manager（下称 PM）新增/调整 SSH 密钥交换算法（KEX）的开发者或 AI。
PM 内嵌 Apache MINA sshd 3.0.0 服务端并打包 Bouncy Castle，默认 KEX 列表已把后量子混合算法
（`mlkem768x25519-sha256`、`sntrup761x25519-sha512` 等）置于最前。自定义 KEX 名会被解析为
sshd 3.0.0 的 `BuiltinDHFactories` factory 并**真正写入** `sshd.setKeyExchangeFactories(...)` 列表开头。

## 一、系统工作原理

- 接口：`com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`（由 PM 主模组在运行时提供）。
- 加载：PM 启动时扫描服务端根目录下的 `ssh-ext/kex/` 文件夹，对每个 jar 创建独立 `URLClassLoader`，
  读取 `META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer` SPI 并实例化。
- 应用：合并所有自定义器的 `kexAlgorithms()`（jar 名字典序），按名称在 `BuiltinDHFactories` 枚举中
  解析（忽略大小写），置于列表开头后接 sshd 默认 KEX 列表。无法解析的名称跳过并 WARN。
- 兄弟文件夹：`ssh-ext/ciphers/`、`ssh-ext/mac/`、`ssh-ext/compression/` 使用同一接口，
  分别对应 cipher / MAC / compression 自定义，规范见各自 SKILL.md。

## 二、接口契约

```java
package com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;
// KEX 模块只需覆盖：
String id();
default List<String> kexAlgorithms() { return List.of(); }   // 本模块关注此项
```

## 三、可用的 KEX 算法名（sshd 3.0.0 内置，名称须与 getName() 一致）

后量子混合 KEX（需要 Bouncy Castle，PM 已内置）：

| 名称 | 说明 |
|---|---|
| `mlkem768x25519-sha256` | ML-KEM-768 + X25519（RFC 10042，OpenSSH 默认首选，PM 默认第一） |
| `sntrup761x25519-sha512` | Streamlined NTRU Prime + X25519 |
| `sntrup761x25519-sha512@openssh.com` | 同上，OpenSSH 别名 |
| `mlkem768nistp256-sha256` | ML-KEM-768 + NIST P-256 |
| `mlkem1024nistp384-sha384` | ML-KEM-1024 + NIST P-384 |

纯后量子 KEX：

| 名称 | 说明 |
|---|---|
| `mlkem512-sha256` / `mlkem768-sha256` / `mlkem1024-sha384` | 纯 ML-KEM（draft-harrison-sshm-mlkem） |

传统 KEX：

| 名称 | 说明 |
|---|---|
| `curve25519-sha256` / `curve25519-sha256@libssh.org` / `curve448-sha512` | XDH |
| `ecdh-sha2-nistp256` / `ecdh-sha2-nistp384` / `ecdh-sha2-nistp521` | ECDH |
| `diffie-hellman-group-exchange-sha256` | DH group exchange |
| `diffie-hellman-group14-sha256` ~ `diffie-hellman-group18-sha512` | 固定 DH 组 |
| `diffie-hellman-group1-sha1`、`diffie-hellman-group14-sha1` | 弱算法，生产环境禁止 |

服务端默认 KEX 顺序（`BaseBuilder.DEFAULT_KEX_PREFERENCE`）：后量子混合算法在最前，
依次为 `mlkem768x25519-sha256`, `sntrup761x25519-sha512`, `sntrup761x25519-sha512@openssh.com`,
`mlkem1024nistp384-sha384`, `mlkem768nistp256-sha256`, `mlkem1024-sha384`, `mlkem768-sha256`,
`mlkem512-sha256`，其后是 curve25519 / curve448 / ecdh / dhg 系列。

## 四、项目模板

纯 Java 21 项目：

```
pm-ssh-kex-pq-first/
├── build.gradle
├── settings.gradle
└── src/main/
    ├── java/com/example/pmssh/PqFirstKex.java
    └── resources/
        └── META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer
```

`build.gradle`：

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

实现类示例（把 sntrup761 提到协商首位）：

```java
package com.example.pmssh;

import com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;

import java.util.List;

public final class PqFirstKex implements SshTransportCustomizer {
    @Override public String id() { return "pq-first"; }

    @Override public List<String> kexAlgorithms() {
        return List.of("sntrup761x25519-sha512", "mlkem768x25519-sha256");
    }
}
```

SPI 声明文件内容：

```
com.example.pmssh.PqFirstKex
```

## 五、打包红线（必须遵守）

1. **零依赖 Minecraft**：禁止引用 `net.minecraft.*`、`dev.architectury.*`、loader 类。
2. **绝对禁止打包**：`org.apache.sshd`、`org.bouncycastle`、`com.sun.jna`、`com.pty4j`、
   `net.i2p.crypto.eddsa`、`com.xiaoze_qwq_.processmanager` 接口类本身
   （PM 已把 sshd/BC 重定位到 `shadow` 包下，重复携带会冲突）。
3. 第三方库必须 shadow 重定位到模块私有包。
4. `unzip -l` 自检包根目录，不得出现上述红线包。

## 六、安装与验证清单（置于服务器根目录）

1. 将模块 jar 放入服务器根目录 `ssh-ext/kex/` 文件夹。
2. 启动日志应出现 `PM-Ext loaded transport customizer '<id>' from <jar名>` 与
   `PM-Ext applied KEX algorithm: <算法名>`。
3. `/pm ext list` 确认 jar 状态 SUCCESS 且 KEX 列表正确。
4. `ssh -v -p <mc端口> <实例>@<host>` 的输出中 `kex: algorithm:` 应显示协商到的 KEX；
   指定 `-o KexAlgorithms=sntrup761x25519-sha512` 应成功（证明后量子 KEX 可用）。
5. 放入一个不存在的 KEX 名重启，日志应有 `PM-Ext unknown KEX algorithm '...' ignored`，SSH 仍可连接。
6. 移除 jar 重启后恢复 sshd 3.0.0 默认 KEX 列表。

## 七、安全红线

- 生产环境禁止把 `diffie-hellman-group1-sha1` / `*-sha1` 置入自定义列表。
- 优先使用后量子混合 KEX；不要降级到纯传统 KEX 作为唯一选项。
- 不记录任何密钥交换中间值或会话密钥。
