package io.github.duduri97.spatial.ops;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class PortalBffOpsController {

    private final TwoPhaseFileAndAsyncJobService opsService;

    public PortalBffOpsController(TwoPhaseFileAndAsyncJobService opsService) {
        this.opsService = opsService;
    }

    @PostMapping("/files/stage")
    public TwoPhaseFileAndAsyncJobService.FileGroupRecord stageFile(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId,
            @RequestBody Map<String, String> body) {
        String name = body.getOrDefault("fileName", "sample.geojson");
        String sample = body.getOrDefault("content", "{\"type\":\"FeatureCollection\"}");
        return opsService.stageFile(actorId, name, sample.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/files/{groupId}/commit")
    public TwoPhaseFileAndAsyncJobService.FileGroupRecord commitFile(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId,
            @PathVariable String groupId) {
        return opsService.commitFileGroup(actorId, groupId);
    }

    @GetMapping("/files/committed")
    public List<TwoPhaseFileAndAsyncJobService.FileGroupRecord> listCommitted(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId) {
        return opsService.listCommittedFiles(actorId);
    }

    @PostMapping("/exports/jobs")
    public ResponseEntity<TwoPhaseFileAndAsyncJobService.AsyncExportJob> submitExport(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId,
            @RequestBody Map<String, Object> body) {
        String format = String.valueOf(body.getOrDefault("format", "NDJSON"));
        int rows = Integer.parseInt(String.valueOf(body.getOrDefault("rowCount", 1000)));
        return ResponseEntity.accepted().body(opsService.submitAsyncExport(actorId, format, rows));
    }

    @GetMapping("/exports/jobs/{jobId}")
    public TwoPhaseFileAndAsyncJobService.AsyncExportJob pollExport(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId,
            @PathVariable String jobId) {
        return opsService.pollAsyncExport(actorId, jobId);
    }

    @PostMapping("/resilience/confirm-applied")
    public Map<String, Object> confirmApplied(@RequestBody Map<String, Object> body) {
        String requestId = String.valueOf(body.getOrDefault("requestId", "req-001"));
        String digest = String.valueOf(body.getOrDefault("payloadDigest", "sha256-demo"));
        boolean simTimeout = Boolean.parseBoolean(String.valueOf(body.getOrDefault("simulateTimeoutAfterCommit", "true")));
        return opsService.submitWithConfirmApplied(requestId, digest, simTimeout);
    }

    @PostMapping("/playground/execute")
    public Map<String, Object> playground(@RequestBody Map<String, String> body) {
        return opsService.executeAllowlistedPlayground(body.get("endpointKey"), body.get("crs"));
    }

    @GetMapping("/internal/ping")
    public Map<String, Object> internalPing(
            @RequestHeader(name = "X-Caller-Service") String caller) {
        return Map.of("internalOk", true, "verifiedCaller", caller);
    }
}
