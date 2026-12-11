package io.github.duduri97.spatial.analysis;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/analysis")
public class SpatialAnalysisController {

    private final SpatialAnalysisService analysisService;

    public SpatialAnalysisController(SpatialAnalysisService analysisService) {
        this.analysisService = analysisService;
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog(@RequestParam(defaultValue = "false") boolean simulateFailure) {
        return analysisService.getCachedCatalogWithBackoff(simulateFailure);
    }

    @PostMapping("/execute")
    public SpatialAnalysisService.AnalysisJobRecord execute(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId,
            @RequestBody SpatialAnalysisService.AnalysisRequest request) {
        return analysisService.execute(actorId, request);
    }

    @GetMapping("/history")
    public List<SpatialAnalysisService.AnalysisJobRecord> history(
            @RequestHeader(name = "X-Actor-Id", defaultValue = "demo-user") String actorId) {
        return analysisService.historyForOwner(actorId);
    }
}
