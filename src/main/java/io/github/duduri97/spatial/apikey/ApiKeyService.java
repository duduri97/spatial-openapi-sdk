package io.github.duduri97.spatial.apikey;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.NoSuchElementException;

@Service
public class ApiKeyService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] DUMMY_DIGEST = new byte[32];

    public record IssuedApiKey(
            Long id,
            String keyValue,
            String keyPrefix,
            String applicationName,
            String ownerName,
            ApiKey.Status status,
            int dailyQuota,
            Instant createdAt
    ) {}

    public record ApiKeySummary(
            Long id,
            String keyPrefix,
            String maskedKey,
            String applicationName,
            String ownerName,
            ApiKey.Status status,
            int dailyQuota,
            Instant createdAt,
            Instant approvedAt
    ) {
        public static ApiKeySummary from(ApiKey k) {
            return new ApiKeySummary(
                    k.getId(),
                    k.getKeyPrefix(),
                    k.getMaskedKey(),
                    k.getApplicationName(),
                    k.getOwnerName(),
                    k.getStatus(),
                    k.getDailyQuota(),
                    k.getCreatedAt(),
                    k.getApprovedAt()
            );
        }
    }

    private final ApiKeyRepository apiKeyRepository;

    public ApiKeyService(ApiKeyRepository apiKeyRepository) {
        this.apiKeyRepository = apiKeyRepository;
    }

    @Transactional
    public IssuedApiKey apply(String applicationName, String ownerName, Integer dailyQuota) {
        int quota = (dailyQuota == null || dailyQuota <= 0) ? 1000 : Math.min(dailyQuota, 100_000);
        String rawSecret = "spk_" + generateToken();
        String prefix = extractPrefix(rawSecret);
        String keyHash = sha256Hex(rawSecret);
        ApiKey saved = apiKeyRepository.save(
                new ApiKey(prefix, keyHash, applicationName, ownerName, ApiKey.Status.PENDING, quota));
        return new IssuedApiKey(
                saved.getId(),
                rawSecret,
                saved.getKeyPrefix(),
                saved.getApplicationName(),
                saved.getOwnerName(),
                saved.getStatus(),
                saved.getDailyQuota(),
                saved.getCreatedAt()
        );
    }

    @Transactional
    public void ensureSeededKey(String rawSecret, String applicationName, String ownerName, int dailyQuota) {
        if (rawSecret == null || rawSecret.length() < 16 || !rawSecret.equals(rawSecret.trim())) {
            throw new IllegalArgumentException("Seeded API key must be at least 16 non-whitespace characters");
        }
        String keyHash = sha256Hex(rawSecret);
        if (apiKeyRepository.findByKeyHash(keyHash).isEmpty()) {
            apiKeyRepository.save(new ApiKey(
                    extractPrefix(rawSecret),
                    keyHash,
                    applicationName,
                    ownerName,
                    ApiKey.Status.APPROVED,
                    dailyQuota
            ));
        }
    }

    @Transactional
    public ApiKeySummary approve(Long id) {
        ApiKey key = apiKeyRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("API key not found: " + id));
        key.approve();
        return ApiKeySummary.from(key);
    }

    @Transactional
    public ApiKeySummary revoke(Long id) {
        ApiKey key = apiKeyRepository.findById(id)
                .orElseThrow(() -> new NoSuchElementException("API key not found: " + id));
        key.revoke();
        return ApiKeySummary.from(key);
    }

    @Transactional(readOnly = true)
    public List<ApiKeySummary> listAll() {
        return apiKeyRepository.findAll().stream()
                .map(ApiKeySummary::from)
                .toList();
    }

    /**
     * Authenticates a presented API key without storing plaintext secrets:
     * 1) Looks up candidate rows by non-secret prefix index
     * 2) Compares SHA-256 digests in constant time using MessageDigest.isEqual
     */
    @Transactional(readOnly = true)
    public ApiKey authenticate(String presentedKey) {
        if (presentedKey == null || presentedKey.isBlank() || presentedKey.length() > 128
                || !presentedKey.equals(presentedKey.trim())) {
            return null;
        }
        byte[] presentedDigest = sha256Bytes(presentedKey);
        String prefix = extractPrefix(presentedKey);
        List<ApiKey> candidates = apiKeyRepository.findByKeyPrefix(prefix);
        if (candidates.isEmpty()) {
            // Perform dummy constant-time comparison so empty prefix lookups do not short-circuit timing
            MessageDigest.isEqual(DUMMY_DIGEST, presentedDigest);
            return null;
        }

        ApiKey matched = null;
        for (ApiKey candidate : candidates) {
            byte[] storedDigest = HexFormat.of().parseHex(candidate.getKeyHash());
            if (MessageDigest.isEqual(storedDigest, presentedDigest)) {
                matched = candidate;
            }
        }
        return matched;
    }

    static String extractPrefix(String rawKey) {
        int safeLen = Math.min(10, Math.max(1, rawKey.length() / 2));
        return rawKey.substring(0, safeLen);
    }

    static String sha256Hex(String rawKey) {
        return HexFormat.of().formatHex(sha256Bytes(rawKey));
    }

    private static byte[] sha256Bytes(String rawKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(rawKey.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
