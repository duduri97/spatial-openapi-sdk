package io.github.duduri97.spatial.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Single unified account ledger combining ID/PW, SSO subject binding, and Email-OTP verification.
 * Reversible PII is stored exclusively as AES-256-GCM ciphertext; email lookup uses a dedicated HMAC blind index.
 */
@Entity
@Table(name = "auth_accounts", indexes = {
        @Index(name = "idx_auth_login_id", columnList = "loginId", unique = true),
        @Index(name = "idx_auth_sso_subject", columnList = "ssoSubject", unique = true),
        @Index(name = "idx_auth_email_blind", columnList = "emailBlindIndex", unique = true)
})
public class AuthAccount {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, length = 64)
    private String loginId;

    @Column(unique = true, length = 96)
    private String ssoSubject;

    @Column(length = 255)
    private String passwordHash;

    @Column(nullable = false, length = 512)
    private String displayNameEnc;

    @Column(nullable = false, length = 512)
    private String emailEnc;

    @Column(nullable = false, unique = true, length = 64)
    private String emailBlindIndex;

    @Column(nullable = false)
    private boolean emailVerified;

    @Column(nullable = false, length = 20)
    private String status; // ACTIVE, LOCKED, DISABLED

    @Column(nullable = false)
    private int failedAttempts;

    private Instant lockedAt;

    @Column(nullable = false)
    private boolean passwordChangeRequired;

    @Column(nullable = false, length = 120)
    private String roles;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected AuthAccount() {
    }

    public AuthAccount(
            String loginId,
            String ssoSubject,
            String passwordHash,
            String displayNameEnc,
            String emailEnc,
            String emailBlindIndex,
            boolean emailVerified,
            boolean passwordChangeRequired,
            String roles) {
        this.loginId = loginId;
        this.ssoSubject = ssoSubject;
        this.passwordHash = passwordHash;
        this.displayNameEnc = displayNameEnc;
        this.emailEnc = emailEnc;
        this.emailBlindIndex = emailBlindIndex;
        this.emailVerified = emailVerified;
        this.status = "ACTIVE";
        this.failedAttempts = 0;
        this.passwordChangeRequired = passwordChangeRequired;
        this.roles = roles;
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public Long getId() { return id; }
    public String getLoginId() { return loginId; }
    public String getSsoSubject() { return ssoSubject; }
    public String getPasswordHash() { return passwordHash; }
    public String getDisplayNameEnc() { return displayNameEnc; }
    public String getEmailEnc() { return emailEnc; }
    public String getEmailBlindIndex() { return emailBlindIndex; }
    public boolean isEmailVerified() { return emailVerified; }
    public String getStatus() { return status; }
    public int getFailedAttempts() { return failedAttempts; }
    public Instant getLockedAt() { return lockedAt; }
    public boolean isPasswordChangeRequired() { return passwordChangeRequired; }
    public String getRoles() { return roles; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setPasswordHash(String passwordHash) { this.passwordHash = passwordHash; this.updatedAt = Instant.now(); }
    public void setDisplayNameEnc(String displayNameEnc) { this.displayNameEnc = displayNameEnc; this.updatedAt = Instant.now(); }
    public void setEmailEnc(String emailEnc) { this.emailEnc = emailEnc; this.updatedAt = Instant.now(); }
    public void setEmailVerified(boolean emailVerified) { this.emailVerified = emailVerified; this.updatedAt = Instant.now(); }
    public void setStatus(String status) { this.status = status; this.updatedAt = Instant.now(); }
    public void setFailedAttempts(int failedAttempts) { this.failedAttempts = failedAttempts; this.updatedAt = Instant.now(); }
    public void setLockedAt(Instant lockedAt) { this.lockedAt = lockedAt; this.updatedAt = Instant.now(); }
    public void setPasswordChangeRequired(boolean req) { this.passwordChangeRequired = req; this.updatedAt = Instant.now(); }
    public void setSsoSubject(String ssoSubject) { this.ssoSubject = ssoSubject; this.updatedAt = Instant.now(); }
}
