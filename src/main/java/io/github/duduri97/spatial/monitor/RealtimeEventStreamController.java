package io.github.duduri97.spatial.monitor;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

/**
 * Zero-polling Server-Sent Events (SSE) stream controller supporting standard Last-Event-ID replay.
 */
@RestController
@RequestMapping("/api/v1/stream")
public class RealtimeEventStreamController {

    private final RealtimeEventStreamService streamService;

    public RealtimeEventStreamController(RealtimeEventStreamService streamService) {
        this.streamService = streamService;
    }

    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamEvents(
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventIdHeader,
            @RequestParam(name = "lastEventId", required = false) Long lastEventIdParam) {
        Long cursor = lastEventIdParam;
        if (cursor == null && lastEventIdHeader != null && !lastEventIdHeader.isBlank()) {
            try {
                cursor = Long.parseLong(lastEventIdHeader.trim());
            } catch (NumberFormatException ignored) {
                cursor = null;
            }
        }
        return streamService.subscribe(cursor, 60_000L);
    }

    @GetMapping("/replay")
    public List<RealtimeEventStreamService.StreamEvent> replaySnapshot(
            @RequestParam(defaultValue = "0") long lastEventId) {
        return streamService.replaySince(Math.max(0L, lastEventId));
    }

    @PostMapping("/publish")
    public RealtimeEventStreamService.StreamEvent publishEvent(@RequestBody(required = false) Map<String, String> body) {
        String eventType = body != null && body.get("eventType") != null ? body.get("eventType") : "SECURITY_ALERT";
        String severity = body != null && body.get("severity") != null ? body.get("severity") : "WARN";
        String source = body != null && body.get("source") != null ? body.get("source") : "twin-monitor";
        String message = body != null && body.get("message") != null
                ? body.get("message")
                : "Synthetic telemetry/security event pushed via SSE";
        return streamService.publish(eventType, severity, source, message);
    }

    @GetMapping("/status")
    public RealtimeEventStreamService.StreamStatus status() {
        return streamService.getStatus();
    }
}
