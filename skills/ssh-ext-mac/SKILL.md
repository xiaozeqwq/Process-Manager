---
name: ssh-ext-mac
description: 为 Process Manager 模组开发 SSH 消息认证码（MAC）自定义模块 jar 的完整规范。模块 jar 放入服务器根目录 ssh-ext/mac/ 子文件夹即可被自动加载，自定义 MAC 算法名会写入内嵌 sshd 3.0.0 的 MAC factory 列表开头。
---

# Process Manager SSH MAC 自定义模块开发规范

本规范面向要为 Process Manager（下称 PM）新增/调整 SSH 消息认证码（MAC）的开发者或 AI。
PM 内嵌 Apache MINA sshd 3.0.0，MAC factory 列表可在服务启动前整体替换，
自定义 MAC 名会**真正写入** `sshd.setMacFactories(...)` 列表开头（协商优先级最高）。

## 一、系统工作原理

- 接口：`com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`（PM 运行时提供）。
- 加载：PM 启动时扫描服务端根目录 `ssh-ext/mac/`，每个 jar 独立 `URLClassLoader`，
  读取 SPI `META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`。
- 应用：合并所有自定义器的 `macAlgorithms()`（jar 名字典序），按名称在 `BuiltinMacs` 枚举中解析
  （忽略大小写），置于列表开头后接默认列表；无法解析的名称跳过并 WARN。
- 兄弟文件夹：`ssh-ext/ciphers/`、`ssh-ext/kex/`、`ssh-ext/compression/` 使用同一接口。

## 二、接口契约

```java
// MAC 模块只需覆盖：
String id();
default List<String> macAlgorithms() { return List.of(); }   // 本模块关注此项
```

## 三、可用的 MAC 算法名（sshd 3.0.0 内置）

| 名称 | 说明 |
|---|---|
| `hmac-sha2-256-etm@openssh.com` | Encrypt-then-MAC，默认首选 |
| `hmac-sha2-512-etm@openssh.com` | 同上，512 位 |
| `hmac-sha1-etm@openssh.com` | EtM 但 SHA-1，不推荐 |
| `hmac-sha2-256` / `hmac-sha2-512` | 普通 MAC-then-encrypt |
| `hmac-sha1` / `hmac-sha1-96` / `hmac-md5` / `hmac-md5-96` | 弱算法，生产环境禁止 |

服务端默认 MAC 顺序（`BaseBuilder.DEFAULT_MAC_PREFERENCE`）：
`hmac-sha2-256-etm@openssh.com`, `hmac-sha2-512-etm@openssh.com`, `hmac-sha1-etm@openssh.com`,
`hmac-sha2-256`, `hmac-sha2-512`, `hmac-sha1`。

注意：AEAD cipher（如 `aes256-gcm@openssh.com`、`chacha20-poly1305@openssh.com`）不使用独立 MAC，
此时 MAC 列表不参与协商。

## 四、项目模板

纯 Java 21 项目：

```
pm-ssh-mac-sha2/
├── build.gradle
├── settings.gradle
└── src/main/
    ├── java/com/example/pmssh/Sha2OnlyMac.java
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

实现类示例（只允许 SHA-2 系列 MAC，且 512 优先）：

```java
package com.example.pmssh;

import com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;

import java.util.List;

public final class Sha2OnlyMac implements SshTransportCustomizer {
    @Override public String id() { return "sha2-only-mac"; }

    @Override public List<String> macAlgorithms() {
        return List.of("hmac-sha2-512-etm@openssh.com", "hmac-sha2-256-etm@openssh.com",
                "hmac-sha2-512", "hmac-sha2-256");
    }
}
```

SPI 声明文件内容：

```
com.example.pmssh.Sha2OnlyMac
```

## 五、打包红线（必须遵守）

1. **零依赖 Minecraft**：禁止引用 `net.minecraft.*`、`dev.architectury.*`、loader 类。
2. **绝对禁止打包**：`org.apache.sshd`、`org.bouncycastle`、`com.sun.jna`、`com.pty4j`、
   `net.i2p.crypto.eddsa`、`com.xiaoze_qwq_.processmanager` 接口类本身。
3. 第三方库必须 shadow 重定位到模块私有包。
4. `unzip -l` 自检包根目录，不得出现上述红线包。

## 六、安装与验证清单（置于服务器根目录）

1. 将模块 jar 放入服务器根目录 `ssh-ext/mac/` 文件夹。
2. 启动日志应出现 `PM-Ext loaded transport customizer '<id>' from <jar名>` 与
   `PM-Ext applied MAC algorithm: <算法名>`。
3. `/pm ext list` 确认状态 SUCCESS 且 MAC 列表正确。
4. 用非 AEAD cipher 连接验证：
   `ssh -v -p <mc端口> -c aes256-ctr -o MACs=hmac-sha2-512-etm@openssh.com <实例>@<host>`，
   `ssh -v` 中 `kex: MAC:` 行应显示实际协商的 MAC。
5. 放入不存在的 MAC 名重启，日志应有 `PM-Ext unknown MAC algorithm '...' ignored`，SSH 仍可连接。
6. 移除 jar 重启后恢复默认 MAC 列表。

## 七、安全红线

- 生产环境禁止 `hmac-sha1*`、`hmac-md5*`。
- 优先使用 `hmac-sha2-*-etm@openssh.com`（EtM）。
- 不记录任何 MAC 值或会话数据。
