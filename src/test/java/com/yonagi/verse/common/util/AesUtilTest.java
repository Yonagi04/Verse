package com.yonagi.verse.common.util;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证 {@link AesUtil} 的密钥强度 Fail-Fast 校验、错误消息脱敏以及基础加解密与查找哈希语义。
 */
class AesUtilTest {

    private static final String VALID_AES_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String VALID_PEPPER = Base64.getEncoder().encodeToString(new byte[16]);

    @Test
    void encryptDecryptAndLookupHashRoundTripWithValidKeys() {
        AesUtil aes = new AesUtil(VALID_AES_KEY, VALID_PEPPER);

        String ciphertext = aes.encrypt("13800138000");
        assertNotEquals("13800138000", ciphertext);
        assertEquals("13800138000", aes.decrypt(ciphertext));

        String hash = aes.hashForLookup("13800138000");
        assertEquals(64, hash.length());
        assertEquals(hash, aes.hashForLookup("13800138000"));
    }

    @Test
    void rejectsBlankWhitespacePaddedInvalidBase64AndWeakKeysWithoutLeakingSecrets() {
        String shortKey = Base64.getEncoder().encodeToString(new byte[16]);
        String shortPepper = Base64.getEncoder().encodeToString(new byte[15]);
        String malformedSecret = "secret!with$invalid*base64#chars";

        assertThrows(IllegalArgumentException.class, () -> new AesUtil(null, VALID_PEPPER));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil("   ", VALID_PEPPER));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil(" " + VALID_AES_KEY, VALID_PEPPER));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil(shortKey, VALID_PEPPER));

        assertThrows(IllegalArgumentException.class, () -> new AesUtil(VALID_AES_KEY, null));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil(VALID_AES_KEY, ""));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil(VALID_AES_KEY, VALID_PEPPER + " "));
        assertThrows(IllegalArgumentException.class, () -> new AesUtil(VALID_AES_KEY, shortPepper));

        IllegalArgumentException badKey = assertThrows(
                IllegalArgumentException.class, () -> new AesUtil(malformedSecret, VALID_PEPPER));
        assertFalse(badKey.getMessage().contains("secret!"));
        assertFalse(badKey.getMessage().contains("$"));

        IllegalArgumentException badPepper = assertThrows(
                IllegalArgumentException.class, () -> new AesUtil(VALID_AES_KEY, malformedSecret));
        assertFalse(badPepper.getMessage().contains("secret!"));
        assertFalse(badPepper.getMessage().contains("$"));
    }
}
