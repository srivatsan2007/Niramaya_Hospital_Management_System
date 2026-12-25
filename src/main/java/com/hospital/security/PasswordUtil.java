package com.hospital.security;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Password hashing and verification for Niramaya.
 * New passwords are stored as PBKDF2-HMAC-SHA256 with a random salt.
 * Legacy rows (plain text or unsalted SHA-256) still verify so they can be
 * upgraded to PBKDF2 at the first successful login.
 */
public final class PasswordUtil {

    private static final String PREFIX = "pbkdf2";
    private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    private static final int ITERATIONS = 120000;
    private static final int KEY_LENGTH_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordUtil() {}

    public static String hash(String rawPassword) {
        if (rawPassword == null || rawPassword.isEmpty()) return "";
        try {
            byte[] salt = new byte[SALT_BYTES];
            RANDOM.nextBytes(salt);
            byte[] key = derive(rawPassword, salt, ITERATIONS);
            return PREFIX + "$" + ITERATIONS + "$"
                    + Base64.getEncoder().encodeToString(salt) + "$"
                    + Base64.getEncoder().encodeToString(key);
        } catch (Exception e) {
            throw new IllegalStateException("Password hashing failed", e);
        }
    }

    /**
     * Returns true when rawPassword matches the stored value.
     * Supports PBKDF2, legacy SHA-256 hex and legacy plain text.
     */
    public static boolean verify(String rawPassword, String stored) {
        if (rawPassword == null || rawPassword.isEmpty() || stored == null || stored.isEmpty()) {
            return false;
        }
        if (stored.startsWith(PREFIX + "$")) {
            try {
                String[] parts = stored.split("\\$");
                if (parts.length != 4) return false;
                int iterations = Integer.parseInt(parts[1]);
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] expected = Base64.getDecoder().decode(parts[3]);
                byte[] actual = derive(rawPassword, salt, iterations);
                return MessageDigest.isEqual(expected, actual);
            } catch (Exception e) {
                return false;
            }
        }
        if (stored.equalsIgnoreCase(sha256Hex(rawPassword))) {
            return true;
        }
        return stored.equals(rawPassword);
    }

    /** True when the stored value is not a current PBKDF2 hash and should be upgraded. */
    public static boolean needsRehash(String stored) {
        if (stored == null || stored.isEmpty()) return false;
        if (!stored.startsWith(PREFIX + "$")) return true;
        try {
            String[] parts = stored.split("\\$");
            return parts.length != 4 || Integer.parseInt(parts[1]) < ITERATIONS;
        } catch (Exception e) {
            return true;
        }
    }

    private static byte[] derive(String password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, KEY_LENGTH_BITS);
        try {
            return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String sha256Hex(String raw) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) sb.append('0');
                sb.append(hex);
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
