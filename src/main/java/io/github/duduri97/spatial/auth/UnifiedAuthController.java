package io.github.duduri97.spatial.auth;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Unified Authentication & PII Cryptography REST API (/api/auth/**)
 * supporting ID/PW, SSO assertion exchange (single-use nonce), Email OTP, and AES-GCM/HMAC inspection.
 */
@RestController
@RequestMapping("/api/auth")
public class UnifiedAuthController {

    private final UnifiedAuthService authService;

    public UnifiedAuthController(UnifiedAuthService authService) {
        this.authService = authService;
    }

    public record LoginRequest(String loginId, String password) {}
    public record PasswordChangeRequest(String loginId, String currentPassword, String newPassword) {}
    public record SsoDemoIssueRequest(String subject, String email) {}
    public record SsoExchangeRequest(String assertionToken) {}
    public record OtpIssueRequest(String email, String purpose) {}
    public record OtpVerifyRequest(String email, String purpose, String code) {}

    @PostMapping("/login")
    public ResponseEntity<UnifiedAuthService.AuthTokenResponse> login(@RequestBody LoginRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.loginWithPassword(req.loginId(), req.password()));
    }

    @PostMapping("/password/change")
    public ResponseEntity<Map<String, Object>> changePassword(@RequestBody PasswordChangeRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.changePassword(req.loginId(), req.currentPassword(), req.newPassword()));
    }

    @PostMapping("/sso/issue-demo-assertion")
    public ResponseEntity<Map<String, Object>> issueDemoSso(@RequestBody(required = false) SsoDemoIssueRequest req) {
        String sub = req != null ? req.subject() : null;
        String email = req != null ? req.email() : null;
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.issueDemoSsoAssertion(sub, email));
    }

    @PostMapping("/sso/exchange")
    public ResponseEntity<UnifiedAuthService.AuthTokenResponse> exchangeSso(@RequestBody SsoExchangeRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.exchangeSsoAssertion(req.assertionToken()));
    }

    @PostMapping("/otp/request")
    public ResponseEntity<Map<String, Object>> requestOtp(@RequestBody OtpIssueRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.requestEmailOtp(req.email(), req.purpose(), false));
    }

    @PostMapping("/otp/verify")
    public ResponseEntity<UnifiedAuthService.AuthTokenResponse> verifyOtp(@RequestBody OtpVerifyRequest req) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.verifyEmailOtp(req.email(), req.purpose(), req.code()));
    }

    @PostMapping("/admin/unlock/{loginId}")
    public ResponseEntity<Map<String, Object>> unlock(@PathVariable String loginId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.unlockAccount(loginId));
    }

    @PostMapping("/crypto-inspector/rotate-iv/{loginId}")
    public ResponseEntity<UnifiedAuthService.CryptoAuditRow> rotateIv(@PathVariable String loginId) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.rotatePiiCiphertextIv(loginId));
    }

    @GetMapping("/crypto-inspector")
    public ResponseEntity<List<UnifiedAuthService.CryptoAuditRow>> inspectCrypto() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(authService.inspectUnifiedAccounts());
    }
}
