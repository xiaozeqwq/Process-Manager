package com.xiaoze_qwq_.processmanager.crypto.pq;

import com.xiaoze_qwq_.processmanager.crypto.BcReflection;

import java.lang.reflect.Method;
import java.security.SecureRandom;

/**
 * 后量子（Post-Quantum）ML-DSA 数字签名能力。
 *
 * <p>基于 NIST FIPS 204 的 ML-DSA（BouncyCastle 实现），通过反射调用，
 * 主代码<b>不直接依赖 org.bouncycastle.*</b>；运行期是否可用由 {@link #isAvailable()} 判断。</p>
 */
public final class MlDsa {

    public static final String ALGORITHM = "ML-DSA-65";

    private static final String CLS_KPG = "org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyPairGenerator";
    private static final String CLS_KGPARAMS = "org.bouncycastle.pqc.crypto.mldsa.MLDSAKeyGenerationParameters";
    private static final String CLS_PARAMS = "org.bouncycastle.pqc.crypto.mldsa.MLDSAParameters";
    private static final String CLS_SIGNER = "org.bouncycastle.pqc.crypto.mldsa.MLDSASigner";
    private static final String CLS_PUB = "org.bouncycastle.pqc.crypto.mldsa.MLDSAPublicKeyParameters";
    private static final String CLS_PRIV = "org.bouncycastle.pqc.crypto.mldsa.MLDSAPrivateKeyParameters";
    private static final String CLS_KG_PARAMS_BASE = "org.bouncycastle.crypto.KeyGenerationParameters";
    private static final String CLS_CIPHER_PARAMS = "org.bouncycastle.crypto.CipherParameters";
    private static final String CLS_PWR = "org.bouncycastle.crypto.params.ParametersWithRandom";
    private static final String CLS_KP = "org.bouncycastle.crypto.AsymmetricCipherKeyPair";

    private final byte[] publicKey;
    private final Object privateKeyParameters;

    private MlDsa(byte[] publicKey, Object privateKeyParameters) {
        this.publicKey = publicKey;
        this.privateKeyParameters = privateKeyParameters;
    }

    /** BouncyCastle 的 ML-DSA 实现是否可用。 */
    public static boolean isAvailable() {
        return BcReflection.isPresent(CLS_KPG) && BcReflection.isPresent(CLS_SIGNER);
    }

    /** 生成一对 ML-DSA-65 密钥。 */
    public static MlDsa generate(SecureRandom random) {
        requireAvailable();
        try {
            Class<?> paramsCls = BcReflection.load(CLS_PARAMS);
            Object p65 = paramsCls.getField("ml_dsa_65").get(null);

            Class<?> kgpCls = BcReflection.load(CLS_KPG);
            Object kgp = kgpCls.getConstructor().newInstance();
            Class<?> kgParamsCls = BcReflection.load(CLS_KGPARAMS);
            Object kgParams = kgParamsCls.getConstructor(SecureRandom.class, paramsCls).newInstance(random, p65);
            kgpCls.getMethod("init", BcReflection.load(CLS_KG_PARAMS_BASE)).invoke(kgp, kgParams);

            Object keyPair = kgpCls.getMethod("generateKeyPair").invoke(kgp);
            Class<?> kpCls = BcReflection.load(CLS_KP);
            Object pub = kpCls.getMethod("getPublic").invoke(keyPair);
            Object priv = kpCls.getMethod("getPrivate").invoke(keyPair);

            byte[] pubEncoded = (byte[]) BcReflection.load(CLS_PUB).getMethod("getEncoded").invoke(pub);
            return new MlDsa(pubEncoded, priv);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ML-DSA key generation failed", e);
        }
    }

    /** 公钥编码。 */
    public byte[] publicKey() {
        return publicKey.clone();
    }

    /** 用私钥对消息签名。 */
    public byte[] sign(byte[] message, SecureRandom random) {
        requireAvailable();
        try {
            Class<?> signerCls = BcReflection.load(CLS_SIGNER);
            Class<?> cipherParams = BcReflection.load(CLS_CIPHER_PARAMS);
            Object signer = signerCls.getConstructor().newInstance();
            Object initParams = BcReflection.load(CLS_PWR)
                    .getConstructor(cipherParams, SecureRandom.class)
                    .newInstance(privateKeyParameters, random);
            signerCls.getMethod("init", boolean.class, cipherParams).invoke(signer, true, initParams);
            signerCls.getMethod("update", byte[].class, int.class, int.class)
                    .invoke(signer, message, 0, message.length);
            return (byte[]) signerCls.getMethod("generateSignature").invoke(signer);
        } catch (ReflectiveOperationException e) {
            // generateSignature 声明的受检异常被反射包装为 InvocationTargetException。
            Throwable cause = e.getCause();
            throw new IllegalStateException("ML-DSA signing failed"
                    + (cause != null ? (": " + cause.getMessage()) : ""), e);
        }
    }

    /**
     * 用给定公钥编码验证签名（静态方法，验证方只需公钥）。
     *
     * @param publicKeyEncoded 公钥编码
     * @param message          被签名消息
     * @param signature        签名
     * @return 是否验证通过
     */
    public static boolean verify(byte[] publicKeyEncoded, byte[] message, byte[] signature) {
        requireAvailable();
        try {
            Class<?> paramsCls = BcReflection.load(CLS_PARAMS);
            Object p65 = paramsCls.getField("ml_dsa_65").get(null);
            Object pub = BcReflection.load(CLS_PUB)
                    .getConstructor(paramsCls, byte[].class).newInstance(p65, publicKeyEncoded);

            Class<?> signerCls = BcReflection.load(CLS_SIGNER);
            Class<?> cipherParams = BcReflection.load(CLS_CIPHER_PARAMS);
            Object signer = signerCls.getConstructor().newInstance();
            signerCls.getMethod("init", boolean.class, cipherParams).invoke(signer, false, pub);
            Method update = signerCls.getMethod("update", byte[].class, int.class, int.class);
            update.invoke(signer, message, 0, message.length);
            return (boolean) signerCls.getMethod("verifySignature", byte[].class).invoke(signer, (Object) signature);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** 使用本实例公钥验证签名。 */
    public boolean verify(byte[] message, byte[] signature) {
        return verify(publicKey, message, signature);
    }

    /** 往返自检：对固定消息签名后应能被本机公钥验证通过。 */
    public boolean selfTest() {
        byte[] msg = "Process-Manager ML-DSA self-test".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] sig = sign(msg, new SecureRandom());
        return verify(msg, sig);
    }

    private static void requireAvailable() {
        if (!isAvailable()) {
            throw new IllegalStateException("ML-DSA unavailable (BouncyCastle not present)");
        }
    }
}
