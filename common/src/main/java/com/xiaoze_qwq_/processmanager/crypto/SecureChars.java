package com.xiaoze_qwq_.processmanager.crypto;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 敏感字节/字符擦除工具。
 *
 * <p>Java 的 {@link String} 不可变，一旦创建其内容会驻留内存直至 GC，若进程被内存 Dump
 * 可能直接泄露明文密码。因此凡是需要长期持有或中转密码/密钥的地方，应使用 {@code char[]}
 * 或 {@code byte[]}，并在使用完毕后立即通过本类强制清零。</p>
 *
 * <p>注意：本类只能擦除调用方显式传入的数组；由外部 API（如命令解析、TOML 解析）产生的
 * {@code String} 无法被本类回收，属于已知残留风险。</p>
 */
public final class SecureChars {

    private SecureChars() {
    }

    /** 将字符串转为字符数组（调用方负责随后擦除）。 */
    public static char[] toChars(String s) {
        return s == null ? new char[0] : s.toCharArray();
    }

    /** 清零字符数组；null 安全。 */
    public static void wipe(char[] arr) {
        if (arr != null) {
            Arrays.fill(arr, '\0');
        }
    }

    /** 清零字节数组；null 安全。 */
    public static void wipe(byte[] arr) {
        if (arr != null) {
            Arrays.fill(arr, (byte) 0);
        }
    }

    /** UTF-8 编码副本（调用方负责擦除返回数组）。 */
    public static byte[] utf8(char[] chars) {
        if (chars == null) return new byte[0];
        return new String(chars).getBytes(StandardCharsets.UTF_8);
    }

    /** 常量时间比较两个字符数组（长度不同也按固定代价处理）。 */
    public static boolean constantTimeEquals(char[] a, char[] b) {
        if (a == null || b == null) return a == b;
        int diff = a.length ^ b.length;
        int len = Math.min(a.length, b.length);
        for (int i = 0; i < len; i++) {
            diff |= a[i] ^ b[i];
        }
        return diff == 0;
    }
}
