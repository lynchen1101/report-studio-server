package com.reportstudio.crypto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class PasswordCipherTest {

    @Test
    void roundTripUsesRandomIv() {
        PasswordCipher cipher = new PasswordCipher("report-studio-dev-key");
        String first = cipher.encrypt("123456");
        String second = cipher.encrypt("123456");
        assertNotEquals(first, second);
        assertEquals("123456", cipher.decrypt(first));
        assertEquals("123456", cipher.decrypt(second));
    }
}
