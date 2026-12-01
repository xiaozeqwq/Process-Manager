package com.xiaoze_qwq_.processmanager.ssh;

import java.util.List;

/**
 * SSH 传输层自定义 SPI 接口。扩展 jar 通过实现该接口，在内嵌 SSH 服务启动前，
 * 提供以下可自定义项（sshd 3.0.0 起，这些列表会真正写入服务端的 factory 列表，
 * 自定义算法置于列表开头，协商优先级最高）：
 * <ul>
 *   <li>{@link #kexAlgorithms()} - 密钥交换算法名称列表，将插入到 KEX factory 列表开头</li>
 *   <li>{@link #cipherAlgorithms()} - 会话加密算法名称列表，将插入到 cipher factory 列表开头</li>
 *   <li>{@link #macAlgorithms()} - 消息认证码算法名称列表，将插入到 MAC factory 列表开头</li>
 *   <li>{@link #compressionAlgorithms()} - 压缩算法名称列表，将插入到 compression factory 列表开头</li>
 *   <li>{@link #signatureAlgorithms()} - 签名算法名称列表，将插入到 signature factory 列表开头</li>
 *   <li>{@link #hostKey()} - 自定义主机密钥提供者规范；返回 null 则保持内置 EC‑256 提供者</li>
 * </ul>
 *
 * 算法名必须与 sshd 内置 factory 名称完全一致（如 {@code mlkem768x25519-sha256}、
 * {@code aes256-gcm@openssh.com}、{@code hmac-sha2-256-etm@openssh.com}、{@code zlib@openssh.com}）；
 * 名称无法解析时该项会被跳过并记录 WARN，不影响其余算法与服务启动。
 *
 * 所有默认方法均返回“空/空值”状态，即扩展仅覆盖它关心的那些项。
 */
public interface SshTransportCustomizer {

    /** 该自定义器的唯一标识符。扩展应返回一个稳定的字符串，用于日志与去重。 */
    String id();

    /** 返回要插入到 KEX factory 列表开头的算法名称列表。默认返回空列表。 */
    default List<String> kexAlgorithms() { return List.of(); }

    /** 返回要插入到会话加密 factory 列表开头的算法名称列表。默认返回空列表。 */
    default List<String> cipherAlgorithms() { return List.of(); }

    /** 返回要插入到 MAC factory 列表开头的算法名称列表。默认返回空列表。 */
    default List<String> macAlgorithms() { return List.of(); }

    /** 返回要插入到压缩算法 factory 列表开头的算法名称列表。默认返回空列表。 */
    default List<String> compressionAlgorithms() { return List.of(); }

    /** 返回要插入到签名（公钥）算法列表开头的算法名称列表。默认返回空列表。 */
    default List<String> signatureAlgorithms() { return List.of(); }

    /** 返回自定义主机密钥规范。返回 null 则保持内置 EC‑256 提供者（pm_ssh_hostkey_ec.ser）。 */
    default HostKeySpec hostKey() { return null; }
}