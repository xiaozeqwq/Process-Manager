package com.xiaoze_qwq_.processmanager.crypto;

/**
 * BouncyCastle 反射探测工具。
 *
 * <p>Lite 产物不打包 BouncyCastle，因此主代码<b>禁止直接 import org.bouncycastle.*</b>。
 * 所有需要该库的能力（Argon2id、ML-KEM、ML-DSA）必须先通过本类探测类是否存在，缺失时
 * 静默回退，不向用户打印任何提示。</p>
 *
 * <p>Full 产物在 Shadow 打包时会把 {@code org.bouncycastle} 重定位到
 * {@code com.xiaoze_qwq_.processmanager.shadow.bouncycastle}，而开发环境/单元测试中则是
 * 未重定位的原始包名。因此本类按“原始名 → 重定位名”的顺序解析真实类名，
 * 保证两种运行形态下都能正确加载。</p>
 */
public final class BcReflection {

    private static final String RELOCATED_PREFIX = "com.xiaoze_qwq_.processmanager.shadow.";

    private BcReflection() {
    }

    /** 把 {@code org.bouncycastle.*} 映射为 Shadow 重定位后的包名；其他包名原样返回。 */
    public static String relocatedName(String originalName) {
        if (originalName != null && originalName.startsWith("org.bouncycastle.")) {
            return RELOCATED_PREFIX + originalName;
        }
        return originalName;
    }

    /** 判断某个类是否可被当前类加载器加载（BouncyCastle 是否已打包）。 */
    public static boolean isPresent(String className) {
        return resolve(className) != null;
    }

    /**
     * 解析真实可加载的类：优先原始名，其次重定位名；都不可用返回 null。
     */
    public static Class<?> resolve(String className) {
        if (className == null || className.isEmpty()) return null;
        Class<?> c = tryLoad(className);
        if (c != null) return c;
        String relocated = relocatedName(className);
        if (!relocated.equals(className)) {
            return tryLoad(relocated);
        }
        return null;
    }

    /** 加载类，缺失时抛 {@link IllegalStateException}（调用方应先 {@link #isPresent}）。 */
    public static Class<?> load(String className) {
        Class<?> c = resolve(className);
        if (c == null) {
            throw new IllegalStateException("BouncyCastle class not present: " + className);
        }
        return c;
    }

    private static Class<?> tryLoad(String name) {
        try {
            return Class.forName(name, false, BcReflection.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            return null;
        }
    }
}
