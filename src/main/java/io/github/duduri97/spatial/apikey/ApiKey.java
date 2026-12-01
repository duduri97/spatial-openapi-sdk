package io.github.duduri97.spatial.apikey;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "api_keys", indexes = {
        @Index(name = "idx_api_keys_key_hash", columnList = "keyHash", unique = true),
        @Index(name = "idx_api_keys_key_prefix", columnList = "keyPrefix")
})
public class ApiKey {

    public enum Status {
        PENDING, APPROVED, REVOKED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 16)
    private String keyPrefix;

    @Column(nullable = false, unique = true, length = 64)
    private String keyHash;

    @Column(nullable = false, length = 100)
    private String applicationName;

    @Column(nullable = false, length = 100)
    private String ownerName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Status status;

    @Column(nullable = false)
    private int dailyQuota;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant approvedAt;

    protected ApiKey() {
    }

    public ApiKey(String keyPrefix, String keyHash, String applicationName, String ownerName, Status status, int dailyQuota) {
        this.keyPrefix = keyPrefix;
        this.keyHash = keyHash;
        this.applicationName = applicationName;
        this.ownerName = ownerName;
        this.status = status;
        this.dailyQuota = dailyQuota;
        this.createdAt = Instant.now();
        if (status == Status.APPROVED) {
            this.approvedAt = this.createdAt;
        }
    }

    public void approve() {
        this.status = Status.APPROVED;
        this.approvedAt = Instant.now();
    }

    public void revoke() {
        this.status = Status.REVOKED;
    }

    public String getMaskedKey() {
        return keyPrefix + "***";
    }

    public String getTrackingIdentifier() {
        return "key#" + id + ":" + keyPrefix + "***";
    }

    public Long getId() { return id; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getKeyHash() { return keyHash; }
    public String getApplicationName() { return applicationName; }
    public String getOwnerName() { return ownerName; }
    public Status getStatus() { return status; }
    public int getDailyQuota() { return dailyQuota; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getApprovedAt() { return approvedAt; }
}
