package io.github.duduri97.spatial.telemetry;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@RestController
@RequestMapping("/api/telemetry")
public class TelemetryController {

    private final TelemetryService telemetryService;
    private final ObjectMapper mapper = new ObjectMapper();

    public TelemetryController(TelemetryService telemetryService) {
        this.telemetryService = telemetryService;
    }

    @PostMapping(value = "/events", consumes = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_PLAIN_VALUE})
    public ResponseEntity<Map<String, Object>> ingest(@RequestBody String rawBody) {
        TelemetryService.TelemetryEventRequest req;
        try {
            req = mapper.readValue(rawBody, TelemetryService.TelemetryEventRequest.class);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid telemetry JSON payload"));
        }
        TelemetryEvent saved = telemetryService.recordEvent(req);
        return ResponseEntity.accepted().body(Map.of(
                "accepted", true,
                "id", saved.getId(),
                "eventType", saved.getEventType(),
                "activeDwellSec", saved.getActiveDwellSec()
        ));
    }

    @GetMapping("/summary")
    public TelemetryService.TelemetrySummary summary(@RequestParam(defaultValue = "7") int days) {
        return telemetryService.summarize(days);
    }

    @GetMapping(value = "/report.md", produces = MediaType.TEXT_MARKDOWN_VALUE)
    public String markdownReport(@RequestParam(defaultValue = "7") int days) {
        return telemetryService.toMarkdownReport(days);
    }
}
