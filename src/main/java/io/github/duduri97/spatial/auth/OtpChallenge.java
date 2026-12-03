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
 * Ephemeral Email OTP challenge ledger storing scoped HMAC-SHA256 code hashes (never plaintext codes).
 */
@Entity
@Table(name = "auth_otp_challenges", indexes = {
        @Index(name = "idx_otp_email_purpose", columnList = "emailBlindIndex, purpose, createdAt")
})
public class OtpChallenge {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String accountRef;

    @Column(nullable = false, length = 32)
    private String purpose; // VERIFY_EMAIL, EMAIL_LOGIN

    @Column(nullable = false, length = 64)
    private String emailBlindIndex;

    @Column(nullable = false, length = 64)
    private String codeHash;

    @Column(nullable = false, length = 16)
    private String status; // SENT, USED, DISCARDED

    @Column(nullable = false)
    private int attemptCount;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    private Instant usedAt;

    protected OtpChallenge() {
    }

    public OtpChallenge(String accountRef, String purpose, String emailBlindIndex, String codeHash, Instant expiresAt) {
        this.accountRef = accountRef;
        this.purpose = purpose;
        this.emailBlindIndex = emailBlindIndex;
        this.codeHash = codeHash;
        this.status = "SENT";
        this.attemptCount = 0;
        this.createdAt = Instant.now();
        this.expiresAt = expiresAt;
    }

    public Long getId() { return id; }
    public String getAccountRef() { return accountRef; }
    public String getPurpose() { return purpose; }
    public String getEmailBlindIndex() { return emailBlindIndex; }
    public String getCodeHash() { return codeHash; }
    public String getStatus() { return status; }
    public int getAttemptCount() { return attemptCount; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getUsedAt() { return usedAt; }

    public void setStatus(String status) { this.status = status; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }
    public void setUsedAt(Instant usedAt) { this.usedAt = usedAt; }
}
