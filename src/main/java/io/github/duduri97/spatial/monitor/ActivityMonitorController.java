package io.github.duduri97.spatial.monitor;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/monitor")
public class ActivityMonitorController {

    private final ActivityMonitorService monitorService;

    public ActivityMonitorController(ActivityMonitorService monitorService) {
        this.monitorService = monitorService;
    }

    @PostMapping("/beacon")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> ingestBeacon(@Valid @RequestBody ActivityMonitorService.BeaconRequest request) {
        boolean accepted = monitorService.ingestBeacon(request);
        return Map.of("accepted", accepted, "deduplicated", !accepted);
    }

    @GetMapping("/dashboard")
    public ActivityMonitorService.DashboardResponse dashboard(
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword) {
        return monitorService.getDashboard(channel, status, keyword);
    }
}
