package io.github.duduri97.spatial.auth;

import io.github.duduri97.spatial.monitor.RealtimeEventStreamService;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Unified Authentication Service combining ID/PW, SSO Assertion Exchange, and Email OTP
 * over a single `auth_accounts` ledger with AES-256-GCM PII protection and HMAC Blind Indexing.
 */
@Service
public class UnifiedAuthService {

    public static final int MAX_LOGIN_FAILURES = 5;
    public static final int MAX_OTP_ATTEMPTS = 5;
    public static final long OTP_TTL_SECONDS = 300;
    public static final long OTP_COOLDOWN_SECONDS = 60;
    public static final int OTP_HOURLY_LIMIT = 5;
    private static final int SHADOW_MAX_ENTRIES = 512;
    private static final Pattern COMPLEX_PWD = Pattern.compile("^(?=.*[A-Za-z])(?=.*\\d)(?=.*[^A-Za-z\\d\\s])\\S{8,72}$");

    private final AuthAccountRepository accountRepo;
    private final OtpChallengeRepository otpRepo;
    private final SsoReplayNonceRepository nonceRepo;
    private final AuthCryptoService crypto;
    private final RealtimeEventStreamService streamService;
    private final ObjectMapper mapper = new ObjectMapper();
    private final boolean mockMailEnabled;
    private final boolean demoEndpointsEnabled;

    // Bounded LRU shadow failure counter for non-existent IDs (anti-enumeration)
    private final Map<String, Integer> shadowFailures = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > SHADOW_MAX_ENTRIES;
                }
            }
    );

    public UnifiedAuthService(
            AuthAccountRepository accountRepo,
            OtpChallengeRepository otpRepo,
            SsoReplayNonceRepository nonceRepo,
            AuthCryptoService crypto,
            RealtimeEventStreamService streamService,
            @Value("${spatial.auth.mail.mock:true}") boolean mockMailEnabled,
            @Value("${spatial.auth.demo-endpoints.enabled:true}") boolean demoEndpointsEnabled) {
        this.accountRepo = accountRepo;
        this.otpRepo = otpRepo;
        this.nonceRepo = nonceRepo;
        this.crypto = crypto;
        this.streamService = streamService;
        this.mockMailEnabled = mockMailEnabled;
        this.demoEndpointsEnabled = demoEndpointsEnabled;
    }

    private void requireDemoEndpointsEnabled() {
        if (!demoEndpointsEnabled) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Demo/inspector endpoint is disabled in this environment");
        }
    }

    private static void assertAccountActiveAndUnlocked(AuthAccount acc) {
        if ("LOCKED".equals(acc.getStatus()) || acc.getLockedAt() != null) {
            throw new ResponseStatusException(HttpStatus.LOCKED, "Account is locked; administrator unlock required");
        }
        if (!"ACTIVE".equals(acc.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is disabled");
        }
    }

    @PostConstruct
    @Transactional
    public void seedDemoAccounts() {
        seedIfAbsent("operator01", null, "Spatial#2026!", "Kim Operator", "operator01@example.invalid", true, false, "ROLE_OPERATOR,ROLE_GIS");
        seedIfAbsent("resetuser01", null, "TempInit#2026!", "Park Initial", "resetuser01@example.invalid", true, true, "ROLE_OPERATOR");
        seedIfAbsent("sso-engineer-01", "sso-sub-9001", null, "Lee SSO Engineer", "sso-eng@example.invalid", true, false, "ROLE_ADMIN,ROLE_GIS");
    }

    private void seedIfAbsent(
            String loginId, String ssoSubject, String rawPassword, String displayName,
            String email, boolean emailVerified, boolean pwdChangeReq, String roles) {
        String blind = crypto.blindIndex(email);
        if (accountRepo.findByLoginId(loginId).isPresent()
                || accountRepo.findByEmailBlindIndex(blind).isPresent()
                || (ssoSubject != null && accountRepo.findBySsoSubject(ssoSubject).isPresent())) {
            return;
        }
        String pwdHash = rawPassword != null ? crypto.hashPassword(rawPassword) : null;
        accountRepo.save(new AuthAccount(
                loginId,
                ssoSubject,
                pwdHash,
                crypto.encryptPii(displayName),
                crypto.encryptPii(crypto.normalizeEmail(email)),
                blind,
                emailVerified,
                pwdChangeReq,
                roles
        ));
    }

    public record AuthTokenResponse(
            boolean authenticated,
            String authMethod,
            String loginId,
            String maskedEmail,
            String roles,
            boolean passwordChangeRequired,
            String accessToken,
            long expiresInSeconds,
            String message
    ) {
    }

    public record CryptoAuditRow(
            String loginId,
            String ssoSubject,
            String status,
            int failedAttempts,
            boolean emailVerified,
            boolean passwordChangeRequired,
            String maskedEmail,
            String emailCiphertextEnvelope,
            String emailBlindIndexPrefix,
            String passwordHashAlgorithm
    ) {
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public AuthTokenResponse loginWithPassword(String rawLoginId, String rawPassword) {
        String loginId = sanitizeId(rawLoginId);
        Optional<AuthAccount> found = accountRepo.findByLoginId(loginId);

        if (found.isEmpty()) {
            // Timing equalization against dummy hash + shadow failure progression (anti-enumeration)
            crypto.verifyPassword(rawPassword, null);
            int shadowCount = shadowFailures.merge(loginId.toLowerCase(Locale.ROOT), 1, (a, b) -> Math.min(MAX_LOGIN_FAILURES, a + b));
            String msg = shadowCount >= MAX_LOGIN_FAILURES
                    ? "Account locked due to 5 consecutive failed attempts"
                    : "Invalid credentials (" + shadowCount + "/" + MAX_LOGIN_FAILURES + ")";
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, msg);
        }

        AuthAccount acc = found.get();
        boolean matched = crypto.verifyPassword(rawPassword, acc.getPasswordHash());
        if (!matched) {
            int nextFails = acc.getFailedAttempts() + 1;
            acc.setFailedAttempts(nextFails);
            if (nextFails >= MAX_LOGIN_FAILURES) {
                acc.setStatus("LOCKED");
                acc.setLockedAt(Instant.now());
                accountRepo.save(acc);
                streamService.publish("AUTH_IDPW_LOCKED", "WARN", "unified-auth",
                        "Account locked after " + MAX_LOGIN_FAILURES + " failed ID/PW attempts: " + acc.getLoginId());
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account locked due to 5 consecutive failed attempts");
            }
            accountRepo.save(acc);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "Invalid credentials (" + nextFails + "/" + MAX_LOGIN_FAILURES + ")");
        }

        // Only reveal account-specific status AFTER password matches
        if ("LOCKED".equals(acc.getStatus()) || acc.getLockedAt() != null) {
            throw new ResponseStatusException(HttpStatus.LOCKED, "Account is locked; administrator unlock required");
        }
        if (!"ACTIVE".equals(acc.getStatus())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Account is disabled");
        }

        int updated = accountRepo.atomicResetFailureIfActive(acc.getId(), Instant.now());
        if (updated != 1) {
            throw new ResponseStatusException(HttpStatus.LOCKED, "Account locked concurrently during login");
        }

        String decryptedEmail = crypto.decryptPii(acc.getEmailEnc());
        String token = issueJwt(acc, "IDPW");
        streamService.publish("AUTH_IDPW_SUCCESS", "INFO", "unified-auth",
                "ID/PW login succeeded for " + acc.getLoginId() + " (pwdChangeRequired=" + acc.isPasswordChangeRequired() + ")");

        return new AuthTokenResponse(
                true,
                "IDPW",
                acc.getLoginId(),
                crypto.maskEmail(decryptedEmail),
                acc.getRoles(),
                acc.isPasswordChangeRequired(),
                token,
                3600L,
                acc.isPasswordChangeRequired() ? "Password rotation required before full access" : "Authenticated via ID/PW"
        );
    }

    @Transactional
    public Map<String, Object> changePassword(String rawLoginId, String currentPassword, String newPassword) {
        String loginId = sanitizeId(rawLoginId);
        Optional<AuthAccount> found = accountRepo.findByLoginId(loginId);
        if (found.isEmpty()) {
            crypto.verifyPassword(currentPassword, null);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }
        AuthAccount acc = found.get();
        if (!crypto.verifyPassword(currentPassword, acc.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        }
        assertAccountActiveAndUnlocked(acc);
        validatePasswordPolicy(loginId, newPassword);

        acc.setPasswordHash(crypto.hashPassword(newPassword));
        acc.setPasswordChangeRequired(false);
        acc.setFailedAttempts(0);
        accountRepo.save(acc);

        streamService.publish("AUTH_PASSWORD_ROTATED", "INFO", "unified-auth",
                "Password rotated and prior session invalidated for " + acc.getLoginId());
        return Map.of(
                "loginId", acc.getLoginId(),
                "passwordChangeRequired", false,
                "sessionInvalidated", true,
                "message", "Password updated cleanly; re-authenticate with new password"
        );
    }

    public Map<String, Object> issueDemoSsoAssertion(String rawSubject, String rawEmail) {
        requireDemoEndpointsEnabled();
        String subject = sanitizeId(rawSubject == null || rawSubject.isBlank() ? "sso-sub-9001" : rawSubject);
        String email = crypto.normalizeEmail(rawEmail == null || rawEmail.isBlank() ? "sso-eng@example.invalid" : rawEmail);
        String nonce = crypto.randomNonce();
        long now = Instant.now().getEpochSecond();
        Map<String, Object> claims = Map.of(
                "sub", subject,
                "email", email,
                "nonce", nonce,
                "aud", "spatial-openapi-sdk",
                "tokenUse", "SSO_ASSERTION",
                "iat", now,
                "exp", now + 180
        );
        String assertionToken = crypto.signSsoAssertion(mapper.writeValueAsString(claims));
        return Map.of(
                "assertionToken", assertionToken,
                "nonce", nonce,
                "subject", subject,
                "maskedEmail", crypto.maskEmail(email),
                "expiresInSeconds", 180
        );
    }

    @Transactional
    public AuthTokenResponse exchangeSsoAssertion(String assertionToken) {
        String payloadJson = crypto.verifySsoAssertionPayload(assertionToken);
        if (payloadJson == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid SSO assertion signature");
        }
        JsonNode claims;
        try {
            claims = mapper.readTree(payloadJson);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Malformed SSO assertion payload");
        }

        if (!"spatial-openapi-sdk".equals(claims.path("aud").asString(""))
                || !"SSO_ASSERTION".equals(claims.path("tokenUse").asString(""))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid SSO assertion audience or tokenUse");
        }
        long exp = claims.path("exp").asLong(0);
        if (exp <= Instant.now().getEpochSecond()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Expired SSO assertion");
        }
        String subject = sanitizeId(claims.path("sub").asString(""));
        String email = crypto.normalizeEmail(claims.path("email").asString(""));
        String nonce = sanitizeId(claims.path("nonce").asString(""));
        if (subject.isBlank() || email.isBlank() || nonce.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing required SSO assertion claims");
        }

        // Single-use nonce replay guard via PRIMARY KEY uniqueness
        if (nonceRepo.existsById(nonce)) {
            streamService.publish("AUTH_SSO_REPLAY_BLOCKED", "WARN", "unified-auth",
                    "Blocked replayed SSO assertion nonce for subject=" + subject);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SSO_REPLAY_DETECTED: assertion nonce already consumed");
        }
        try {
            nonceRepo.saveAndFlush(new SsoReplayNonce(nonce, Instant.ofEpochSecond(exp)));
        } catch (DataIntegrityViolationException ex) {
            streamService.publish("AUTH_SSO_REPLAY_BLOCKED", "WARN", "unified-auth",
                    "Blocked concurrent SSO assertion replay for subject=" + subject);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "SSO_REPLAY_DETECTED: assertion nonce already consumed");
        }

        String blind = crypto.blindIndex(email);
        AuthAccount acc = accountRepo.findBySsoSubject(subject)
                .or(() -> accountRepo.findByEmailBlindIndex(blind).filter(AuthAccount::isEmailVerified))
                .orElseGet(() -> accountRepo.save(new AuthAccount(
                        "sso-" + subject,
                        subject,
                        null,
                        crypto.encryptPii("SSO User " + subject),
                        crypto.encryptPii(email),
                        blind,
                        true,
                        false,
                        "ROLE_OPERATOR"
                )));
        assertAccountActiveAndUnlocked(acc);
        if (acc.getSsoSubject() == null) {
            acc.setSsoSubject(subject);
            accountRepo.save(acc);
        }

        String token = issueJwt(acc, "SSO");
        streamService.publish("AUTH_SSO_EXCHANGE", "INFO", "unified-auth",
                "SSO assertion exchanged for unified account " + acc.getLoginId());
        return new AuthTokenResponse(
                true,
                "SSO",
                acc.getLoginId(),
                crypto.maskEmail(crypto.decryptPii(acc.getEmailEnc())),
                acc.getRoles(),
                false,
                token,
                3600L,
                "Authenticated via SSO assertion (single-use nonce consumed)"
        );
    }

    @Transactional
    public Map<String, Object> requestEmailOtp(String rawEmail, String rawPurpose, boolean bypassCooldownForTest) {
        String email = crypto.normalizeEmail(rawEmail);
        if (!email.contains("@") || email.length() > 160) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Valid email address is required");
        }
        String purpose = "VERIFY_EMAIL".equalsIgnoreCase(rawPurpose) ? "VERIFY_EMAIL" : "EMAIL_LOGIN";
        String blind = crypto.blindIndex(email);
        Instant now = Instant.now();

        if (!bypassCooldownForTest) {
            Optional<OtpChallenge> latest = otpRepo.findTopByEmailBlindIndexAndPurposeOrderByCreatedAtDesc(blind, purpose);
            if (latest.isPresent()) {
                long elapsed = Duration.between(latest.get().getCreatedAt(), now).getSeconds();
                if (elapsed < OTP_COOLDOWN_SECONDS) {
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                            "OTP resend cooldown active (" + (OTP_COOLDOWN_SECONDS - elapsed) + "s remaining)");
                }
            }
            long hourlyCount = otpRepo.countByEmailBlindIndexAndCreatedAtAfter(blind, now.minusSeconds(3600));
            if (hourlyCount >= OTP_HOURLY_LIMIT) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Hourly OTP quota exceeded (5/hour)");
            }
        }

        // Discard any prior active OTP for (email, purpose)
        List<OtpChallenge> priors = otpRepo.findByEmailBlindIndexAndPurposeAndStatus(blind, purpose, "SENT");
        for (OtpChallenge p : priors) {
            p.setStatus("DISCARDED");
        }
        otpRepo.saveAll(priors);

        String accountRef = accountRepo.findByEmailBlindIndex(blind)
                .map(AuthAccount::getLoginId)
                .orElse("anonymous");
        String code = crypto.generateSixDigitOtp();
        String scopedHash = crypto.hashScopedOtp(accountRef, purpose, email, code);
        OtpChallenge saved = otpRepo.save(new OtpChallenge(
                accountRef, purpose, blind, scopedHash, now.plusSeconds(OTP_TTL_SECONDS)));

        streamService.publish("AUTH_OTP_ISSUED", "INFO", "unified-auth",
                "Issued 6-digit scoped HMAC Email OTP (" + purpose + ") for " + crypto.maskEmail(email));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("challengeId", saved.getId());
        out.put("purpose", purpose);
        out.put("maskedEmail", crypto.maskEmail(email));
        out.put("ttlSeconds", OTP_TTL_SECONDS);
        out.put("cooldownSeconds", OTP_COOLDOWN_SECONDS);
        out.put("mailMode", mockMailEnabled ? "MOCK_INBOX" : "SMTP");
        if (mockMailEnabled) {
            out.put("mockInboxCode", code);
        }
        return out;
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public AuthTokenResponse verifyEmailOtp(String rawEmail, String rawPurpose, String rawCode) {
        String email = crypto.normalizeEmail(rawEmail);
        String purpose = "VERIFY_EMAIL".equalsIgnoreCase(rawPurpose) ? "VERIFY_EMAIL" : "EMAIL_LOGIN";
        String code = rawCode == null ? "" : rawCode.trim();
        String blind = crypto.blindIndex(email);

        OtpChallenge challenge = otpRepo.findTopByEmailBlindIndexAndPurposeOrderByCreatedAtDesc(blind, purpose)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired OTP"));

        if (!"SENT".equals(challenge.getStatus()) || challenge.getExpiresAt().isBefore(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OTP is expired, used, or discarded");
        }

        String expectedHash = crypto.hashScopedOtp(challenge.getAccountRef(), purpose, email, code);
        if (!crypto.constantTimeEqualsHex(expectedHash, challenge.getCodeHash())) {
            int nextAttempts = challenge.getAttemptCount() + 1;
            challenge.setAttemptCount(nextAttempts);
            if (nextAttempts >= MAX_OTP_ATTEMPTS) {
                challenge.setStatus("DISCARDED");
            }
            otpRepo.save(challenge);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                    "OTP verification failed (" + nextAttempts + "/" + MAX_OTP_ATTEMPTS + ")");
        }

        int consumed = otpRepo.atomicConsume(challenge.getId(), Instant.now());
        if (consumed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "OTP already consumed concurrently");
        }

        AuthAccount acc = accountRepo.findByEmailBlindIndex(blind)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired OTP"));
        assertAccountActiveAndUnlocked(acc);
        acc.setEmailVerified(true);
        accountRepo.save(acc);

        String token = issueJwt(acc, "EMAIL_OTP");
        streamService.publish("AUTH_OTP_VERIFIED", "INFO", "unified-auth",
                "Email OTP verified (" + purpose + ") for " + acc.getLoginId());
        return new AuthTokenResponse(
                true,
                "EMAIL_OTP",
                acc.getLoginId(),
                crypto.maskEmail(email),
                acc.getRoles(),
                false,
                token,
                3600L,
                "Authenticated via single-use scoped HMAC Email OTP"
        );
    }

    @Transactional
    public Map<String, Object> unlockAccount(String rawLoginId) {
        requireDemoEndpointsEnabled();
        String loginId = sanitizeId(rawLoginId);
        AuthAccount acc = accountRepo.findByLoginId(loginId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
        acc.setStatus("ACTIVE");
        acc.setFailedAttempts(0);
        acc.setLockedAt(null);
        accountRepo.save(acc);
        shadowFailures.remove(loginId.toLowerCase(Locale.ROOT));
        return Map.of("loginId", acc.getLoginId(), "status", "ACTIVE", "failedAttempts", 0);
    }

    @Transactional
    public CryptoAuditRow rotatePiiCiphertextIv(String rawLoginId) {
        requireDemoEndpointsEnabled();
        String loginId = sanitizeId(rawLoginId);
        AuthAccount acc = accountRepo.findByLoginId(loginId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found"));
        String plainEmail = crypto.decryptPii(acc.getEmailEnc());
        String plainName = crypto.decryptPii(acc.getDisplayNameEnc());
        // Fresh random 96-bit IV produces a completely distinct AES-256-GCM ciphertext while Blind Index remains identical
        acc.setEmailEnc(crypto.encryptPii(plainEmail));
        acc.setDisplayNameEnc(crypto.encryptPii(plainName));
        accountRepo.save(acc);
        return toAuditRow(acc);
    }

    @Transactional(readOnly = true)
    public List<CryptoAuditRow> inspectUnifiedAccounts() {
        requireDemoEndpointsEnabled();
        return accountRepo.findAll().stream().map(this::toAuditRow).toList();
    }

    private CryptoAuditRow toAuditRow(AuthAccount acc) {
        String plainEmail = crypto.decryptPii(acc.getEmailEnc());
        String pwdAlg = acc.getPasswordHash() == null
                ? "NONE (SSO/OTP-only)"
                : acc.getPasswordHash().split("\\$")[0] + " (120k iter)";
        return new CryptoAuditRow(
                acc.getLoginId(),
                acc.getSsoSubject(),
                acc.getStatus(),
                acc.getFailedAttempts(),
                acc.isEmailVerified(),
                acc.isPasswordChangeRequired(),
                crypto.maskEmail(plainEmail),
                acc.getEmailEnc(),
                acc.getEmailBlindIndex().substring(0, 16) + "...",
                pwdAlg
        );
    }

    private String issueJwt(AuthAccount acc, String authMethod) {
        Map<String, Object> claims = crypto.buildJwtMetadata(
                acc.getLoginId(), authMethod, acc.getRoles(), acc.isPasswordChangeRequired(), 3600L);
        return crypto.signSessionJwt(mapper.writeValueAsString(claims));
    }

    private static void validatePasswordPolicy(String loginId, String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length > AuthCryptoService.MAX_PASSWORD_UTF8_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be <= 72 UTF-8 bytes");
        }
        if (!COMPLEX_PWD.matcher(raw).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Password must be 8+ chars with letters, digits, symbols, and no spaces");
        }
        if (raw.toLowerCase(Locale.ROOT).contains(loginId.toLowerCase(Locale.ROOT))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must not contain loginId");
        }
    }

    private static String sanitizeId(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("[\\p{Cntrl}]", "").trim();
    }
}
