---
name: ssh-ext-compression
description: 为 Process Manager 模组开发 SSH 压缩算法（Compression）自定义模块 jar 的完整规范。模块 jar 放入服务器根目录 ssh-ext/compression/ 子文件夹即可被自动加载，自定义压缩算法名会写入内嵌 sshd 3.0.0 的 compression factory 列表开头。
---

# Process Manager SSH Compression 自定义模块开发规范

本规范面向要为 Process Manager（下称 PM）新增/调整 SSH 压缩算法（Compression）的开发者或 AI。
PM 内嵌 Apache MINA sshd 3.0.0，compression factory 列表可在服务启动前整体替换，
自定义压缩名会**真正写入** `sshd.setCompressionFactories(...)` 列表开头。

## 一、系统工作原理

- 接口：`com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`（PM 运行时提供）。
- 加载：PM 启动时扫描服务端根目录 `ssh-ext/compression/`，每个 jar 独立 `URLClassLoader`，
  读取 SPI `META-INF/services/com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer`。
- 应用：合并所有自定义器的 `compressionAlgorithms()`（jar 名字典序），按名称在
  `BuiltinCompressions` 枚举中解析（忽略大小写），置于列表开头后接默认列表；无法解析的名称跳过并 WARN。
- 兄弟文件夹：`ssh-ext/ciphers/`、`ssh-ext/kex/`、`ssh-ext/mac/` 使用同一接口。

## 二、接口契约

```java
// Compression 模块只需覆盖：
String id();
default List<String> compressionAlgorithms() { return List.of(); }   // 本模块关注此项
```

## 三、可用的压缩算法名（sshd 3.0.0 内置）

| 名称 | 说明 |
|---|---|
| `none` | 不压缩（默认首选，服务端默认第一项） |
| `zlib` | 标准 zlib 压缩（仅在认证成功后启用） |
| `zlib@openssh.com` | 延迟压缩（delayed，OpenSSH 风格，认证后才启用） |

服务端默认压缩顺序（`ServerBuilder.DEFAULT_COMPRESSION_FACTORIES`）：
`none`, `zlib`, `zlib@openssh.com`。

压缩只在用户认证成功之后才会启用（RFC 4253），因此协商列表中 `none` 始终存在时
客户端无法强制要求压缩；如需启用压缩，把 `zlib@openssh.com` 或 `zlib` 置于自定义列表开头即可。

## 四、项目模板

纯 Java 21 项目：

```
pm-ssh-compression-zlib/
├── build.gradle
├── settings.gradle
└── src/main/
    ├── java/com/example/pmssh/ZlibCompression.java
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

实现类示例（优先延迟压缩）：

```java
package com.example.pmssh;

import com.xiaoze_qwq_.processmanager.ssh.SshTransportCustomizer;

import java.util.List;

public final class ZlibCompression implements SshTransportCustomizer {
    @Override public String id() { return "zlib-delayed"; }

    @Override public List<String> compressionAlgorithms() {
        return List.of("zlib@openssh.com", "zlib");
    }
}
```

SPI 声明文件内容：

```
com.example.pmssh.ZlibCompression
```

## 五、打包红线（必须遵守）

1. **零依赖 Minecraft**：禁止引用 `net.minecraft.*`、`dev.architectury.*`、loader 类。
2. **绝对禁止打包**：`org.apache.sshd`、`org.bouncycastle`、`com.sun.jna`、`com.pty4j`、
   `net.i2p.crypto.eddsa`、`com.xiaoze_qwq_.processmanager` 接口类本身。
3. 第三方库必须 shadow 重定位到模块私有包。
4. `unzip -l` 自检包根目录，不得出现上述红线包。

## 六、安装与验证清单（置于服务器根目录）

1. 将模块 jar 放入服务器根目录 `ssh-ext/compression/` 文件夹。
2. 启动日志应出现 `PM-Ext loaded transport customizer '<id>' from <jar名>` 与
   `PM-Ext applied compression algorithm: <算法名>`。
3. `/pm ext list` 确认状态 SUCCESS 且 compression 列表正确。
4. `ssh -v -p <mc端口> -o Compression=yes <实例>@<host>`，`ssh -v` 中 `kex: compression:` 行
   应显示 `zlib@openssh.com`（或 `zlib`）。
5. 放入不存在的压缩名重启，日志应有 `PM-Ext unknown compression algorithm '...' ignored`，SSH 仍可连接。
6. 移除 jar 重启后恢复默认（`none` 优先）。

## 七、安全红线

- 压缩会增大流量分析的侧信道风险（CRIME 类攻击），生产环境如无带宽压力建议保持 `none` 优先。
- 若启用压缩，必须使用 `zlib@openssh.com`（认证后启用），不要在认证前启用压缩。
- 不记录任何会话内容。
