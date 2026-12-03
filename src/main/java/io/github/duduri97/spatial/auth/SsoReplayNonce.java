package io.github.duduri97.spatial.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Single-use SSO assertion nonce ledger enforcing replay resistance via PRIMARY KEY uniqueness.
 */
@Entity
@Table(name = "auth_sso_nonces")
public class SsoReplayNonce {

    @Id
    @Column(length = 96)
    private String nonce;

    @Column(nullable = false)
    private Instant issuedAt;

    @Column(nullable = false)
    private Instant expiresAt;

    protected SsoReplayNonce() {
    }

    public SsoReplayNonce(String nonce, Instant expiresAt) {
        this.nonce = nonce;
        this.issuedAt = Instant.now();
        this.expiresAt = expiresAt;
    }

    public String getNonce() { return nonce; }
    public Instant getIssuedAt() { return issuedAt; }
    public Instant getExpiresAt() { return expiresAt; }
}
