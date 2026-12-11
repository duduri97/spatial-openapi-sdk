package io.github.duduri97.spatial.ops;

import io.github.duduri97.spatial.security.SecurityGuardrails;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Clean-room Portal BFF operational resilience patterns:
 * 1. Two-phase attachment ledger (STAGED / cmptn=N -> COMMITTED / cmptn=Y) with uploader ownership enforcement.
 * 2. Async export job queue (202 Accepted -> owner-isolated status polling; non-owners receive 404).
 * 3. Upstream timeout reconciliation (`confirmApplied`) to prevent duplicate submissions when an upstream returns 504/timeout.
 * 4. Strict allowlisted OpenAPI Playground (fixed 5 endpoints; blocks arbitrary URL SSRF).
 */
@Service
public class TwoPhaseFileAndAsyncJobService {

    public record FileGroupRecord(
            String fileGroupId,
            String ownerId,
            String fileName,
            String detectedMime,
            boolean committed,
            Instant updatedAt
    ) {
    }

    public record AsyncExportJob(
            String jobId,
            String ownerId,
            String format,
            int rowCount,
            String status,
            Instant createdAt
    ) {
    }

    public record UpstreamLedgerState(
            String requestId,
            String status,
            String payloadDigest,
            Instant updatedAt
    ) {
    }

    private final Map<String, FileGroupRecord> fileGroups = new ConcurrentHashMap<>();
    private final Map<String, AsyncExportJob> exportJobs = new ConcurrentHashMap<>();
    private final Map<String, UpstreamLedgerState> upstreamLedger = new ConcurrentHashMap<>();

    public FileGroupRecord stageFile(String ownerId, String fileName, byte[] sampleBytes) {
        SecurityGuardrails.assertResourceOwnership(ownerId, ownerId, fileName);
        String mime = SecurityGuardrails.detectSafeUploadType(fileName, sampleBytes);
        String groupId = "fg-" + UUID.randomUUID().toString().substring(0, 8);
        FileGroupRecord rec = new FileGroupRecord(groupId, ownerId, fileName, mime, false, Instant.now());
        fileGroups.put(groupId, rec);
        return rec;
    }

    public FileGroupRecord commitFileGroup(String ownerId, String groupId) {
        FileGroupRecord existing = fileGroups.get(groupId);
        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File group not found");
        }
        if (!existing.ownerId().equals(ownerId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "IDOR_BLOCKED: file group belongs to another uploader");
        }
        FileGroupRecord committed = new FileGroupRecord(
                existing.fileGroupId(), existing.ownerId(), existing.fileName(), existing.detectedMime(), true, Instant.now());
        fileGroups.put(groupId, committed);
        return committed;
    }

    public List<FileGroupRecord> listCommittedFiles(String ownerId) {
        return fileGroups.values().stream()
                .filter(f -> f.committed() && f.ownerId().equals(ownerId))
                .toList();
    }

    public AsyncExportJob submitAsyncExport(String ownerId, String format, int rowCount) {
        String safeFormat = "CSV".equalsIgnoreCase(format) ? "CSV" : "NDJSON";
        int boundedRows = Math.max(1, Math.min(100_000, rowCount));
        String jobId = "exp-" + UUID.randomUUID().toString().substring(0, 8);
        AsyncExportJob job = new AsyncExportJob(jobId, ownerId, safeFormat, boundedRows, "COMPLETED", Instant.now());
        exportJobs.put(jobId, job);
        return job;
    }

    public AsyncExportJob pollAsyncExport(String actorId, String jobId) {
        AsyncExportJob job = exportJobs.get(jobId);
        // Owner isolation: non-owners receive 404 to prevent job-ID enumeration
        if (job == null || !job.ownerId().equals(actorId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Export job not found");
        }
        return job;
    }

    /**
     * Simulates upstream 504 timeout reconciliation (`confirmApplied`):
     * When a downstream mutation times out after committing on the remote ledger,
     * re-reads the ledger to confirm whether the state + digest already transitioned.
     */
    public Map<String, Object> submitWithConfirmApplied(String requestId, String payloadDigest, boolean simulateTimeoutAfterCommit) {
        if (simulateTimeoutAfterCommit) {
            // Remote ledger actually committed before network timeout
            upstreamLedger.put(requestId, new UpstreamLedgerState(requestId, "APPLIED", payloadDigest, Instant.now()));
        }
        UpstreamLedgerState current = upstreamLedger.get(requestId);
        if (current != null && "APPLIED".equals(current.status()) && payloadDigest.equals(current.payloadDigest())) {
            return Map.of(
                    "requestId", requestId,
                    "reconciled", true,
                    "confirmedApplied", true,
                    "duplicatePrevented", true,
                    "message", "Upstream timeout reconciled cleanly: mutation confirmed already applied"
            );
        }
        upstreamLedger.put(requestId, new UpstreamLedgerState(requestId, "APPLIED", payloadDigest, Instant.now()));
        return Map.of(
                "requestId", requestId,
                "reconciled", false,
                "confirmedApplied", true,
                "duplicatePrevented", false,
                "message", "Applied cleanly on first attempt"
        );
    }

    /**
     * Strict 5-endpoint allowlisted OpenAPI Playground preventing arbitrary-URL SSRF.
     */
    public Map<String, Object> executeAllowlistedPlayground(String endpointKey, String crs) {
        String key = endpointKey == null ? "" : endpointKey.trim().toUpperCase();
        String safeCrs = SecurityGuardrails.stripCrlf(crs == null || crs.isBlank() ? "EPSG:5186" : crs);
        long t0 = System.nanoTime();
        Map<String, Object> samplePayload = switch (key) {
            case "SPATIAL_LAYERS" -> Map.of("endpoint", "/openapi/ogc/collections", "crs", safeCrs, "layerCount", 4);
            case "TRANSFORM_CRS" -> Map.of("endpoint", "/openapi/v1/transform", "from", "EPSG:4326", "to", safeCrs, "status", "OK");
            case "ANALYSIS_TYPES" -> Map.of("endpoint", "/api/v1/analysis/catalog", "types", List.of("BUFFER", "DISTANCE", "AREA_LENGTH", "INTERSECT_CHECK", "BBOX_CLIP", "CENTROID"));
            case "MVT_COMPARE" -> Map.of("endpoint", "/api/v1/tiles/compare-bandwidth", "bandwidthSavedPct", 96.5);
            case "TELEMETRY_SUMMARY" -> Map.of("endpoint", "/api/telemetry/summary", "windowDays", 7);
            default -> throw new ResponseStatusException(HttpStatus.FORBIDDEN, "PLAYGROUND_SSRF_BLOCKED: endpoint not in fixed allowlist");
        };
        double elapsedMs = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;
        return Map.of(
                "allowlisted", true,
                "endpointKey", key,
                "httpStatus", 200,
                "elapsedMs", elapsedMs,
                "payload", samplePayload
        );
    }
}
