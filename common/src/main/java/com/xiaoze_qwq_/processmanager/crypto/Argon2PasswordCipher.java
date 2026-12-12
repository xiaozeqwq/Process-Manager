package com.xiaoze_qwq_.processmanager.crypto;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Argon2id 密码算法模块（基于 BouncyCastle，通过反射加载）。
 *
 * <p>本类<b>不直接 import org.bouncycastle.*</b>，因此在没有 BouncyCastle 的 Lite 产物中
 * 也能正常加载；调用 {@link #isAvailable()} 判断底层库是否存在，不可用时由注册表静默跳过。</p>
 *
 * <p>输出格式：{@code argon2id$v=19$m=<KiB>,t=<iter>,p=<lanes>$<saltB64>$<hashB64>}，
 * 自识别、可跨版本校验。</p>
 */
public final class Argon2PasswordCipher implements PasswordCipher {

    public static final String ID = "argon2id";
    private static final String PREFIX = ID + "$";
    /** BouncyCastle 的 Argon2 类型常量 ARGON2_id = 2，版本常量 ARGON2_VERSION_13 = 0x13。 */
    private static final int ARGON2_ID = 2;
    private static final int VERSION_13 = 0x13;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BYTES = 64;
    private static final int ITERATIONS = 3;
    private static final int MEMORY_KIB = 1 << 16; // 64 MiB
    private static final int PARALLELISM = 2;
    private static final SecureRandom RNG = new SecureRandom();

    private static final String BC_GENERATOR = "org.bouncycastle.crypto.generators.Argon2BytesGenerator";
    private static final String BC_PARAMS = "org.bouncycastle.crypto.params.Argon2Parameters";

    @Override
    public String id() {
        return ID;
    }

    /** 底层 BouncyCastle 是否可用。 */
    public static boolean isAvailable() {
        return BcReflection.isPresent(BC_GENERATOR) && BcReflection.isPresent(BC_PARAMS);
    }

    @Override
    public String hash(char[] plain) {
        byte[] salt = new byte[SALT_BYTES];
        RNG.nextBytes(salt);
        byte[] derived = derive(plain == null ? new char[0] : plain, salt,
                ITERATIONS, MEMORY_KIB, PARALLELISM);
        return PREFIX + "v=19" + "$"
                + "m=" + MEMORY_KIB + ",t=" + ITERATIONS + ",p=" + PARALLELISM + "$"
                + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(derived);
    }

    @Override
    public boolean verify(char[] plain, String stored) {
        if (plain == null || stored == null || !stored.startsWith(PREFIX)) return false;
        String[] parts = stored.split("\\$");
        if (parts.length != 5) return false;
        try {
            String[] cost = parts[2].split(",");
            int mem = -1;
            int iter = -1;
            int lanes = -1;
            for (String c : cost) {
                if (c.startsWith("m=")) mem = Integer.parseInt(c.substring(2));
                else if (c.startsWith("t=")) iter = Integer.parseInt(c.substring(2));
                else if (c.startsWith("p=")) lanes = Integer.parseInt(c.substring(2));
            }
            if (mem <= 0 || iter <= 0 || lanes <= 0) return false;
            byte[] salt = Base64.getDecoder().decode(parts[3]);
            byte[] expected = Base64.getDecoder().decode(parts[4]);
            byte[] actual = derive(plain, salt, iter, mem, lanes);
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public boolean matches(String stored) {
        return stored != null && stored.startsWith(PREFIX)
                && stored.indexOf('$', PREFIX.length()) > 0;
    }

    /** 通过反射调用 BouncyCastle 的 Argon2BytesGenerator 派生密钥。 */
    private static byte[] derive(char[] password, byte[] salt, int iterations, int memoryKib, int lanes) {
        try {
            Class<?> paramsCls = BcReflection.load(BC_PARAMS);
            Class<?> builderCls = BcReflection.load(BC_PARAMS + "$Builder");
            Constructor<?> builderCtor = builderCls.getConstructor(int.class);
            Object builder = builderCtor.newInstance(ARGON2_ID);
            builderCls.getMethod("withSalt", byte[].class).invoke(builder, (Object) salt);
            builderCls.getMethod("withIterations", int.class).invoke(builder, iterations);
            builderCls.getMethod("withMemoryAsKB", int.class).invoke(builder, memoryKib);
            builderCls.getMethod("withParallelism", int.class).invoke(builder, lanes);
            builderCls.getMethod("withVersion", int.class).invoke(builder, VERSION_13);
            Object params = builderCls.getMethod("build").invoke(builder);

            Class<?> genCls = BcReflection.load(BC_GENERATOR);
            Object gen = genCls.getConstructor().newInstance();
            genCls.getMethod("init", paramsCls).invoke(gen, params);
            byte[] out = new byte[KEY_BYTES];
            genCls.getMethod("generateBytes", char[].class, byte[].class).invoke(gen, password, out);
            return out;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Argon2id unavailable", e);
        }
    }
}
