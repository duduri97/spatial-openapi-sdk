package io.github.duduri97.spatial.reconcile;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Interactive API for triggering Dry-Run / Live two-stage reconciliation and inspecting audit runs.
 */
@RestController
@RequestMapping("/api/v1/reconcile")
public class FacilityReconciliationController {

    private final FacilityReconciliationService service;

    public FacilityReconciliationController(FacilityReconciliationService service) {
        this.service = service;
    }

    @PostMapping("/run")
    public FacilityReconciliationService.ReconciliationRunSummary runReconciliation(
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestParam(defaultValue = "NORMAL") String scenario) {
        return service.executeCycle(dryRun, scenario);
    }

    @GetMapping("/runs")
    public List<FacilityReconciliationService.ReconciliationRunSummary> listRuns() {
        return service.listRuns();
    }
}
