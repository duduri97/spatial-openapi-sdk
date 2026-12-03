package io.github.duduri97.spatial.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

/**
 * Pure JDK 21 JCA cryptographic service separating primitives strictly by security purpose:
 * - Reversible PII (email, displayName): AES-256-GCM (random 96-bit IV + 128-bit auth tag, versioned envelope)
 * - Encrypted Email Lookup: HMAC-SHA256 Blind Index with a dedicated key (O(1) UNIQUE lookup without weak deterministic AES)
 * - Passwords: Irreversible PBKDF2WithHmacSHA256 (120,000 iterations, 16B salt, 72B UTF-8 ceiling, dummy-hash timing equalization)
 * - Scoped OTP & HS256 Session/SSO Tokens: Constant-time HMAC-SHA256 verification
 */
@Service
public class AuthCryptoService {

    public static final int MAX_PASSWORD_UTF8_BYTES = 72;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int PBKDF2_ITERATIONS = 120_000;
    private static final int PBKDF2_KEY_BITS = 256;
    private static final String KEY_VERSION = "v1:k1";

    // Process-scoped ephemeral keys used only when explicit env secrets are omitted
    // (keeps multiple Spring test contexts in the same JVM consistent without any hardcoded secret)
    private static final SecureRandom PROCESS_RANDOM = new SecureRandom();
    private static final byte[] EPHEMERAL_PII_KEY = randomKeyBytes();
    private static final byte[] EPHEMERAL_BLIND_KEY = randomKeyBytes();
    private static final byte[] EPHEMERAL_SIGN_KEY = randomKeyBytes();

    private final SecureRandom secureRandom = new SecureRandom();
    private final byte[] piiAesKey;
    private final byte[] blindIndexKey;
    private final byte[] jwtSigningKey;
    private final byte[] ssoSigningKey;
    private final byte[] otpSigningKey;
    private final String dummyPasswordHash;

    public AuthCryptoService(
            @Value("${spatial.auth.pii-key:}") String piiKeySeed,
            @Value("${spatial.auth.blind-key:}") String blindKeySeed,
            @Value("${spatial.auth.signing-key:}") String signingKeySeed) {
        this.piiAesKey = derive32ByteKey(piiKeySeed, "pii-aes-256-gcm", EPHEMERAL_PII_KEY);
        this.blindIndexKey = derive32ByteKey(blindKeySeed, "hmac-blind-index", EPHEMERAL_BLIND_KEY);
        byte[] baseSigning = derive32ByteKey(signingKeySeed, "base-signing", EPHEMERAL_SIGN_KEY);
        this.jwtSigningKey = deriveSubkey(baseSigning, "jwt-session-hs256");
        this.ssoSigningKey = deriveSubkey(baseSigning, "sso-assertion-hs256");
        this.otpSigningKey = deriveSubkey(baseSigning, "otp-scoped-hmac");
        this.dummyPasswordHash = hashPassword("DummyTimingEqualization#2026!");
    }

    public String encryptPii(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(piiAesKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + cipherBytes.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherBytes, 0, combined, iv.length, cipherBytes.length);
            return KEY_VERSION + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(combined);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PII AES-256-GCM encryption failed", ex);
        }
    }

    public String decryptPii(String envelope) {
        if (envelope == null || envelope.isBlank()) {
            return null;
        }
        String[] parts = envelope.split(":", 3);
        if (parts.length != 3 || !"v1".equals(parts[0])) {
            throw new IllegalArgumentException("Unsupported ciphertext envelope format");
        }
        try {
            byte[] combined = Base64.getUrlDecoder().decode(parts[2]);
            if (combined.length < GCM_IV_BYTES + 16) {
                throw new IllegalArgumentException("Malformed AES-GCM payload");
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] cipherBytes = new byte[combined.length - GCM_IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(combined, GCM_IV_BYTES, cipherBytes, 0, cipherBytes.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(piiAesKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(cipherBytes);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PII AES-256-GCM decryption or auth-tag verification failed", ex);
        }
    }

    public String normalizeEmail(String rawEmail) {
        return rawEmail == null ? "" : rawEmail.trim().toLowerCase(Locale.ROOT);
    }

    public String blindIndex(String rawEmail) {
        String normalized = normalizeEmail(rawEmail);
        return HexFormat.of().formatHex(hmacSha256(blindIndexKey, normalized.getBytes(StandardCharsets.UTF_8)));
    }

    public String hashPassword(String rawPassword) {
        if (rawPassword == null || rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_UTF8_BYTES) {
            throw new IllegalArgumentException("Password exceeds 72-byte UTF-8 ceiling");
        }
        byte[] salt = new byte[16];
        secureRandom.nextBytes(salt);
        byte[] derived = pbkdf2(rawPassword.toCharArray(), salt, PBKDF2_ITERATIONS);
        return "pbkdf2_sha256$" + PBKDF2_ITERATIONS + "$"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(salt) + "$"
                + Base64.getUrlEncoder().withoutPadding().encodeToString(derived);
    }

    public boolean verifyPassword(String rawPassword, String storedHashOrNull) {
        String targetHash = (storedHashOrNull == null || storedHashOrNull.isBlank())
                ? dummyPasswordHash
                : storedHashOrNull;
        if (rawPassword == null || rawPassword.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_UTF8_BYTES) {
            // Equalize timing against dummy hash before rejecting
            verifyAgainstParsedHash("invalid-timing-pad", dummyPasswordHash);
            return false;
        }
        boolean matched = verifyAgainstParsedHash(rawPassword, targetHash);
        return storedHashOrNull != null && !storedHashOrNull.isBlank() && matched;
    }

    private boolean verifyAgainstParsedHash(String rawPassword, String encoded) {
        String[] parts = encoded.split("\\$");
        if (parts.length != 4 || !"pbkdf2_sha256".equals(parts[0])) {
            return false;
        }
        int iterations = Integer.parseInt(parts[1]);
        byte[] salt = Base64.getUrlDecoder().decode(parts[2]);
        byte[] expected = Base64.getUrlDecoder().decode(parts[3]);
        byte[] actual = pbkdf2(rawPassword.toCharArray(), salt, iterations);
        return MessageDigest.isEqual(expected, actual);
    }

    public String generateSixDigitOtp() {
        int num = secureRandom.nextInt(1_000_000);
        return String.format(Locale.ROOT, "%06d", num);
    }

    public String hashScopedOtp(String subject, String purpose, String normalizedEmail, String code) {
        String material = subject + "\n" + purpose + "\n" + normalizedEmail + "\n" + code;
        return HexFormat.of().formatHex(hmacSha256(otpSigningKey, material.getBytes(StandardCharsets.UTF_8)));
    }

    public boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public String signSessionJwt(String payloadJson) {
        return signWithKey(payloadJson, jwtSigningKey);
    }

    public String signSsoAssertion(String payloadJson) {
        return signWithKey(payloadJson, ssoSigningKey);
    }

    public String verifySsoAssertionPayload(String token) {
        return verifyWithKey(token, ssoSigningKey);
    }

    private String signWithKey(String payloadJson, byte[] key) {
        String headerB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payloadB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = headerB64 + "." + payloadB64;
        String sigB64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmacSha256(key, signingInput.getBytes(StandardCharsets.UTF_8)));
        return signingInput + "." + sigB64;
    }

    private String verifyWithKey(String token, byte[] key) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(key, signingInput.getBytes(StandardCharsets.UTF_8));
        byte[] providedSig;
        try {
            providedSig = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException ex) {
            return null;
        }
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            return null;
        }
        return new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
    }

    public String maskEmail(String rawEmail) {
        if (rawEmail == null || !rawEmail.contains("@")) {
            return "***";
        }
        int at = rawEmail.indexOf('@');
        String local = rawEmail.substring(0, at);
        String domain = rawEmail.substring(at);
        String prefix = local.length() <= 2 ? local.substring(0, 1) : local.substring(0, 2);
        return prefix + "***" + domain;
    }

    public String randomNonce() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public Map<String, Object> buildJwtMetadata(String sub, String authMethod, String roles, boolean pwdChangeReq, long ttlSec) {
        long now = Instant.now().getEpochSecond();
        return Map.of(
                "sub", sub,
                "authMethod", authMethod,
                "roles", roles,
                "pwdChangeRequired", pwdChangeReq,
                "jti", randomNonce(),
                "iat", now,
                "exp", now + ttlSec
        );
    }

    private static byte[] randomKeyBytes() {
        byte[] bytes = new byte[32];
        PROCESS_RANDOM.nextBytes(bytes);
        return bytes;
    }

    private byte[] derive32ByteKey(String configured, String label, byte[] ephemeralFallback) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            if (configured != null && configured.trim().length() >= 16) {
                return sha.digest((label + ":" + configured.trim()).getBytes(StandardCharsets.UTF_8));
            }
            return ephemeralFallback.clone();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static byte[] deriveSubkey(byte[] master, String domainLabel) {
        return hmacSha256(master, domainLabel.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] pbkdf2(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, PBKDF2_KEY_BITS);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return skf.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("PBKDF2 derivation failed", ex);
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 failed", ex);
        }
    }
}
