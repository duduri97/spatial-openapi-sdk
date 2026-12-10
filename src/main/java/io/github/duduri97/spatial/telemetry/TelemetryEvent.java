package io.github.duduri97.spatial.telemetry;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Privacy-first, cookieless telemetry event storing anonymous session activity,
 * active dwell seconds (tab-visible time only), and feature interaction keys.
 * Zero PII (no IP, no user-agent fingerprint, no cookies, no email).
 */
@Entity
@Table(name = "telemetry_events", indexes = {
        @Index(name = "idx_telemetry_created_at", columnList = "created_at"),
        @Index(name = "idx_telemetry_session_app", columnList = "session_id, app_id"),
        @Index(name = "idx_telemetry_feature", columnList = "feature_key")
})
public class TelemetryEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(name = "app_id", nullable = false, length = 48)
    private String appId;

    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    @Column(name = "feature_key", nullable = false, length = 64)
    private String featureKey;

    @Column(name = "page_path", nullable = false, length = 160)
    private String pagePath;

    @Column(name = "referrer_host", nullable = false, length = 120)
    private String referrerHost;

    @Column(name = "active_dwell_sec", nullable = false)
    private int activeDwellSec;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected TelemetryEvent() {
    }

    public TelemetryEvent(
            String sessionId,
            String appId,
            String eventType,
            String featureKey,
            String pagePath,
            String referrerHost,
            int activeDwellSec,
            Instant createdAt) {
        this.sessionId = sessionId;
        this.appId = appId;
        this.eventType = eventType;
        this.featureKey = featureKey;
        this.pagePath = pagePath;
        this.referrerHost = referrerHost;
        this.activeDwellSec = activeDwellSec;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getAppId() {
        return appId;
    }

    public String getEventType() {
        return eventType;
    }

    public String getFeatureKey() {
        return featureKey;
    }

    public String getPagePath() {
        return pagePath;
    }

    public String getReferrerHost() {
        return referrerHost;
    }

    public int getActiveDwellSec() {
        return activeDwellSec;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
