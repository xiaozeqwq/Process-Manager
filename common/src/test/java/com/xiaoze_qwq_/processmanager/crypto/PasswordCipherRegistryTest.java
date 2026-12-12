package com.xiaoze_qwq_.processmanager.crypto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PasswordCipherRegistryTest {

    private static char[] c(String s) {
        return s.toCharArray();
    }

    @Test
    void bcryptRoundTrip() {
        PasswordCipher bcrypt = PasswordCipherRegistry.get("bcrypt");
        assertNotNull(bcrypt);
        String hash = bcrypt.hash(c("secret-password-123"));
        assertTrue(bcrypt.verify(c("secret-password-123"), hash));
        assertFalse(bcrypt.verify(c("wrong"), hash));
        assertTrue(hash.startsWith("$2b$"), "bcrypt hash should carry its native prefix");
    }

    @Test
    void bcryptSaltsAreRandom() {
        PasswordCipher bcrypt = PasswordCipherRegistry.get("bcrypt");
        assertFalse(bcrypt.hash(c("same")).equals(bcrypt.hash(c("same"))));
    }

    @Test
    void pbkdf2RoundTrip() {
        PasswordCipher pbkdf2 = PasswordCipherRegistry.get("pbkdf2-sha512");
        assertNotNull(pbkdf2);
        String hash = pbkdf2.hash(c("another-secret-456"));
        assertTrue(hash.startsWith("pbkdf2-sha512$"), "new format must be self-identifying");
        assertTrue(pbkdf2.verify(c("another-secret-456"), hash));
        assertFalse(pbkdf2.verify(c("wrong"), hash));
    }

    @Test
    void pbkdf2LegacyFormatStillVerifies() {
        PasswordCipher pbkdf2 = PasswordCipherRegistry.get("pbkdf2-sha512");
        String modern = pbkdf2.hash(c("legacy-check"));
        String legacy = modern.substring("pbkdf2-sha512$".length());
        assertTrue(pbkdf2.matchesLegacy(legacy), "legacy format should be detected as legacy");
        assertFalse(pbkdf2.matches(legacy), "legacy format must not match the modern format");
        assertTrue(pbkdf2.verify(c("legacy-check"), legacy));
        assertFalse(pbkdf2.verify(c("wrong"), legacy));
    }

    @Test
    void registryDetectsAlgorithmsByFormat() {
        String bcryptHash = PasswordCipherRegistry.get("bcrypt").hash(c("x"));
        assertEquals("bcrypt", PasswordCipherRegistry.detect(bcryptHash).id());

        String pbkdf2Hash = PasswordCipherRegistry.get("pbkdf2-sha512").hash(c("x"));
        assertEquals("pbkdf2-sha512", PasswordCipherRegistry.detect(pbkdf2Hash).id());

        String legacy = pbkdf2Hash.substring("pbkdf2-sha512$".length());
        assertEquals("pbkdf2-sha512", PasswordCipherRegistry.detect(legacy).id());

        assertNull(PasswordCipherRegistry.detect("garbage"));
        assertNull(PasswordCipherRegistry.detect(""));
        assertNull(PasswordCipherRegistry.detect(null));
    }

    @Test
    void registryVerifyAutoDetects() {
        String hash = PasswordCipherRegistry.get("bcrypt").hash(c("auto-detect"));
        assertTrue(PasswordCipherRegistry.verify(c("auto-detect"), hash));
        assertFalse(PasswordCipherRegistry.verify(c("wrong"), hash));
        assertFalse(PasswordCipherRegistry.verify(c("x"), "unknown-format"));
    }

    @Test
    void defaultCipherSwitchesAndHashes() {
        String original = PasswordCipherRegistry.getDefaultId();
        try {
            assertTrue(PasswordCipherRegistry.setDefault("pbkdf2-sha512"));
            assertEquals("pbkdf2-sha512", PasswordCipherRegistry.getDefaultId());
            String hash = PasswordCipherRegistry.hash(c("default-alg"));
            assertTrue(hash.startsWith("pbkdf2-sha512$"));

            assertFalse(PasswordCipherRegistry.setDefault("does-not-exist"));
            assertEquals("pbkdf2-sha512", PasswordCipherRegistry.getDefaultId());
        } finally {
            assertTrue(PasswordCipherRegistry.setDefault(original));
        }
    }

    @Test
    void argon2idAvailableWithBouncyCastle() {
        // 测试类路径引入了 bcprov，因此 Argon2id 应可用且已注册。
        assertTrue(Argon2PasswordCipher.isAvailable(), "bcprov on test classpath should expose Argon2");
        PasswordCipher argon2 = PasswordCipherRegistry.get("argon2id");
        assertNotNull(argon2, "argon2id should be registered when BouncyCastle is present");
        String hash = argon2.hash(c("argon-secret-789"));
        assertTrue(hash.startsWith("argon2id$"), "argon2 hash must be self-identifying");
        assertTrue(argon2.verify(c("argon-secret-789"), hash));
        assertFalse(argon2.verify(c("wrong"), hash));
        assertEquals("argon2id", PasswordCipherRegistry.detect(hash).id());
    }

    @Test
    void builtinsAreRegistered() {
        assertTrue(PasswordCipherRegistry.isRegistered("bcrypt"));
        assertTrue(PasswordCipherRegistry.isRegistered("pbkdf2-sha512"));
        assertTrue(PasswordCipherRegistry.ids().contains("bcrypt"));
        assertTrue(PasswordCipherRegistry.isOptionalAlgorithm("argon2id"));
    }

    @Test
    void malformedStoredValuesAreRejected() {
        PasswordCipher pbkdf2 = PasswordCipherRegistry.get("pbkdf2-sha512");
        assertFalse(pbkdf2.verify(c("x"), "pbkdf2-sha512$"));
        assertFalse(pbkdf2.verify(c("x"), "pbkdf2-sha512$abc"));
        assertFalse(pbkdf2.verify(c("x"), "pbkdf2-sha512$0$abc$abc"));
        assertFalse(pbkdf2.verify(c("x"), "pbkdf2-sha512$bad$abc$abc"));
        PasswordCipher bcrypt = PasswordCipherRegistry.get("bcrypt");
        assertFalse(bcrypt.verify(c("x"), ""));
        assertFalse(bcrypt.verify(c("x"), null));
        assertFalse(pbkdf2.verify(null, "pbkdf2-sha512$1$aa$bb"));
    }
}
