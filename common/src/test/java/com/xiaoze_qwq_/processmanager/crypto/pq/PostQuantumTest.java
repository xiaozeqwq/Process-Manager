package com.xiaoze_qwq_.processmanager.crypto.pq;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostQuantumTest {

    @Test
    void mlKemEncapsulationRoundTrip() {
        assertTrue(MlKem.isAvailable(), "bcprov on test classpath should expose ML-KEM");
        MlKem kem = MlKem.generate(new SecureRandom());
        MlKem.Encapsulation enc = kem.encapsulate(new SecureRandom());
        byte[] recovered = kem.decapsulate(enc.ciphertext());
        assertTrue(MessageDigest.isEqual(enc.secret(), recovered), "decapsulation must recover the shared secret");
        assertFalse(enc.secret().length == 0);
        assertTrue(kem.selfTest());
    }

    @Test
    void mlDsaSignVerifyRoundTrip() {
        assertTrue(MlDsa.isAvailable(), "bcprov on test classpath should expose ML-DSA");
        MlDsa dsa = MlDsa.generate(new SecureRandom());
        byte[] msg = "signed payload".getBytes(StandardCharsets.UTF_8);
        byte[] sig = dsa.sign(msg, new SecureRandom());
        assertTrue(MlDsa.verify(dsa.publicKey(), msg, sig), "valid signature must verify");
        assertFalse(MlDsa.verify(dsa.publicKey(), "tampered".getBytes(StandardCharsets.UTF_8), sig),
                "signature must not verify for a different message");
        assertTrue(dsa.selfTest());
    }
}
