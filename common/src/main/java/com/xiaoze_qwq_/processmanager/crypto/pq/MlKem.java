package com.xiaoze_qwq_.processmanager.crypto.pq;

import com.xiaoze_qwq_.processmanager.crypto.BcReflection;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.security.SecureRandom;

/**
 * 后量子（Post-Quantum）ML-KEM 密钥封装能力。
 *
 * <p>基于 NIST FIPS 203 的 ML-KEM（BouncyCastle 实现），通过反射调用，
 * 主代码<b>不直接依赖 org.bouncycastle.*</b>，以便在 Lite 产物（不含 BouncyCastle）中
 * 也能加载本类；运行期是否可用由 {@link #isAvailable()} 判断。</p>
 */
public final class MlKem {

    public static final String ALGORITHM = "ML-KEM-1024";

    private static final String CLS_KPG = "org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator";
    private static final String CLS_KGPARAMS = "org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters";
    private static final String CLS_PARAMS = "org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters";
    private static final String CLS_GEN = "org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator";
    private static final String CLS_EXTRACTOR = "org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor";
    private static final String CLS_PRIV = "org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters";
    private static final String CLS_PUB = "org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters";
    private static final String CLS_SWE = "org.bouncycastle.crypto.SecretWithEncapsulation";
    private static final String CLS_KG_PARAMS_BASE = "org.bouncycastle.crypto.KeyGenerationParameters";
    private static final String CLS_AKP = "org.bouncycastle.crypto.params.AsymmetricKeyParameter";
    private static final String CLS_KP = "org.bouncycastle.crypto.AsymmetricCipherKeyPair";

    private final byte[] publicKey;
    private final Object privateKeyParameters;

    private MlKem(byte[] publicKey, Object privateKeyParameters) {
        this.publicKey = publicKey;
        this.privateKeyParameters = privateKeyParameters;
    }

    /** BouncyCastle 的 ML-KEM 实现是否可用。 */
    public static boolean isAvailable() {
        return BcReflection.isPresent(CLS_KPG) && BcReflection.isPresent(CLS_GEN)
                && BcReflection.isPresent(CLS_EXTRACTOR);
    }

    /** 生成一对 ML-KEM-1024 密钥。 */
    public static MlKem generate(SecureRandom random) {
        requireAvailable();
        try {
            Class<?> paramsCls = BcReflection.load(CLS_PARAMS);
            Object ml1024 = paramsCls.getField("ml_kem_1024").get(null);

            Class<?> kgpCls = BcReflection.load(CLS_KPG);
            Object kgp = kgpCls.getConstructor().newInstance();
            Class<?> kgParamsCls = BcReflection.load(CLS_KGPARAMS);
            Object kgParams = kgParamsCls.getConstructor(SecureRandom.class, paramsCls).newInstance(random, ml1024);
            kgpCls.getMethod("init", BcReflection.load(CLS_KG_PARAMS_BASE)).invoke(kgp, kgParams);

            Object keyPair = kgpCls.getMethod("generateKeyPair").invoke(kgp);
            Class<?> kpCls = BcReflection.load(CLS_KP);
            Object pub = kpCls.getMethod("getPublic").invoke(keyPair);
            Object priv = kpCls.getMethod("getPrivate").invoke(keyPair);

            byte[] pubEncoded = (byte[]) BcReflection.load(CLS_PUB).getMethod("getEncoded").invoke(pub);
            return new MlKem(pubEncoded, priv);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ML-KEM key generation failed", e);
        }
    }

    /** 公钥编码（用于分发给封装方）。 */
    public byte[] publicKey() {
        return publicKey.clone();
    }

    /** 用本机公钥做一次封装，返回 {共享密钥, 密文}。 */
    public Encapsulation encapsulate(SecureRandom random) {
        requireAvailable();
        try {
            Class<?> paramsCls = BcReflection.load(CLS_PARAMS);
            Object ml1024 = paramsCls.getField("ml_kem_1024").get(null);
            Class<?> pubCls = BcReflection.load(CLS_PUB);
            Object pub = pubCls.getConstructor(paramsCls, byte[].class).newInstance(ml1024, publicKey);

            Class<?> genCls = BcReflection.load(CLS_GEN);
            Object gen = genCls.getConstructor(SecureRandom.class).newInstance(random);
            Object secretWithEnc = genCls.getMethod("generateEncapsulated", BcReflection.load(CLS_AKP))
                    .invoke(gen, pub);

            Class<?> sweCls = BcReflection.load(CLS_SWE);
            byte[] secret = (byte[]) sweCls.getMethod("getSecret").invoke(secretWithEnc);
            byte[] ciphertext = (byte[]) sweCls.getMethod("getEncapsulation").invoke(secretWithEnc);
            return new Encapsulation(secret, ciphertext);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ML-KEM encapsulation failed", e);
        }
    }

    /** 用私钥解封装，恢复共享密钥。 */
    public byte[] decapsulate(byte[] ciphertext) {
        requireAvailable();
        try {
            Class<?> extractorCls = BcReflection.load(CLS_EXTRACTOR);
            Class<?> privCls = BcReflection.load(CLS_PRIV);
            Object extractor = extractorCls.getConstructor(privCls).newInstance(privateKeyParameters);
            return (byte[]) extractorCls.getMethod("extractSecret", byte[].class).invoke(extractor, (Object) ciphertext);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ML-KEM decapsulation failed", e);
        }
    }

    /** 往返自检：封装后解封装应得到同一共享密钥。 */
    public boolean selfTest() {
        Encapsulation enc = encapsulate(new SecureRandom());
        byte[] recovered = decapsulate(enc.ciphertext());
        return java.security.MessageDigest.isEqual(enc.secret(), recovered);
    }

    private static void requireAvailable() {
        if (!isAvailable()) {
            throw new IllegalStateException("ML-KEM unavailable (BouncyCastle not present)");
        }
    }

    /** 封装结果：共享密钥 + 密文。 */
    public record Encapsulation(byte[] secret, byte[] ciphertext) {
    }
}
