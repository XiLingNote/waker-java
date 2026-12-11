package com.waker.server.channel.wechat;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-128-ECB media encryption/decryption helper for WeChat iLink protocol.
 */
public final class WechatCrypto {

    private static final String TRANSFORMATION = "AES/ECB/PKCS5Padding";

    private WechatCrypto() {}

    public static int encryptedSize(int plaintextSize) {
        if (plaintextSize < 0) {
            throw new IllegalArgumentException("plaintextSize must be non-negative");
        }
        return ((plaintextSize / 16) + 1) * 16;
    }

    public static byte[] encryptAes128Ecb(byte[] plaintext, byte[] key) {
        validateKey(key);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("AES-128-ECB encryption failed", ex);
        }
    }

    public static byte[] decryptAes128Ecb(byte[] ciphertext, byte[] key) {
        validateKey(key);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            return cipher.doFinal(ciphertext);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("AES-128-ECB decryption failed", ex);
        }
    }

    public static String encodeOutboundMediaKey(byte[] key) {
        validateKey(key);
        String hex = HexFormat.of().formatHex(key);
        return Base64.getEncoder().encodeToString(hex.getBytes(StandardCharsets.UTF_8));
    }

    private static void validateKey(byte[] key) {
        if (key == null || key.length != 16) {
            throw new IllegalArgumentException("AES-128-ECB requires a 16-byte key");
        }
    }
}
