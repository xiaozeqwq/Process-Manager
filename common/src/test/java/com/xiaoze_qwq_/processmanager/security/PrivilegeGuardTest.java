package com.xiaoze_qwq_.processmanager.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivilegeGuardTest {

    @Test
    void validUsernamesAccepted() {
        assertTrue(PrivilegeGuard.isValidUser("minecraft"));
        assertTrue(PrivilegeGuard.isValidUser("pm_svc"));
        assertTrue(PrivilegeGuard.isValidUser("game-1"));
        assertTrue(PrivilegeGuard.isValidUser("a.b"));
    }

    @Test
    void rootAndNumericZeroRejected() {
        assertFalse(PrivilegeGuard.isValidUser("root"));
        assertFalse(PrivilegeGuard.isValidUser("ROOT"));
        assertFalse(PrivilegeGuard.isValidUser("0"));
    }

    @Test
    void injectionAndIllegalCharsRejected() {
        assertFalse(PrivilegeGuard.isValidUser(null));
        assertFalse(PrivilegeGuard.isValidUser(""));
        assertFalse(PrivilegeGuard.isValidUser("a b"));
        assertFalse(PrivilegeGuard.isValidUser("a;rm -rf /"));
        assertFalse(PrivilegeGuard.isValidUser("a&&b"));
        assertFalse(PrivilegeGuard.isValidUser("a|b"));
        assertFalse(PrivilegeGuard.isValidUser("$(id)"));
        assertFalse(PrivilegeGuard.isValidUser("`id`"));
        assertFalse(PrivilegeGuard.isValidUser("-flag"));
        assertFalse(PrivilegeGuard.isValidUser(".."));
        assertFalse(PrivilegeGuard.isValidUser("a/b"));
        assertFalse(PrivilegeGuard.isValidUser("0123456789012345678901234567890123")); // > 32 chars
    }

    @Test
    void buildDropPrefixEmptyForInvalidUser() {
        assertTrue(PrivilegeGuard.buildDropPrefix("bad user; rm").isEmpty());
        assertTrue(PrivilegeGuard.buildDropPrefix("root").isEmpty());
    }
}
