package com.xiaoze_qwq_.processmanager.crypto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecureCharsTest {

    @Test
    void wipeZeroesArray() {
        char[] chars = "secret".toCharArray();
        SecureChars.wipe(chars);
        assertArrayEquals(new char[chars.length], chars);

        byte[] bytes = {1, 2, 3, 4};
        SecureChars.wipe(bytes);
        assertArrayEquals(new byte[bytes.length], bytes);
    }

    @Test
    void constantTimeEqualsWorks() {
        assertTrue(SecureChars.constantTimeEquals("abc".toCharArray(), "abc".toCharArray()));
        assertFalse(SecureChars.constantTimeEquals("abc".toCharArray(), "abd".toCharArray()));
        assertFalse(SecureChars.constantTimeEquals("abc".toCharArray(), "abcd".toCharArray()));
    }
}
