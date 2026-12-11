package io.github.duduri97.spatial.policy;

import io.github.duduri97.spatial.monitor.ErrorFingerprinterService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/ops")
public class RuntimePolicyController {

    private final RuntimePolicyService policyService;
    private final ErrorFingerprinterService fingerprinterService;

    public RuntimePolicyController(
            RuntimePolicyService policyService,
            ErrorFingerprinterService fingerprinterService) {
        this.policyService = policyService;
        this.fingerprinterService = fingerprinterService;
    }

    @GetMapping("/policies")
    public Map<String, Object> listPolicies() {
        return policyService.snapshot();
    }

    @PutMapping("/policies/{code}")
    public RuntimePolicyService.PolicyDefinition updatePolicy(
            @PathVariable String code,
            @RequestBody Map<String, Object> body) {
        int val = Integer.parseInt(String.valueOf(body.get("value")));
        String reason = body.get("reason") == null ? "" : String.valueOf(body.get("reason"));
        return policyService.updatePolicy(code, val, reason);
    }

    @DeleteMapping("/policies/{code}")
    public Map<String, Object> deletePolicy(@PathVariable String code) {
        policyService.deletePolicy(code);
        return Map.of("deleted", true, "code", code);
    }

    @PostMapping("/errors/fingerprint")
    public ErrorFingerprinterService.ErrorGroup ingestError(@RequestBody Map<String, String> body) {
        return fingerprinterService.ingestError(body.getOrDefault("stackTrace", ""));
    }

    @GetMapping("/errors/summary")
    public Map<String, Object> errorSummary() {
        return fingerprinterService.summary();
    }
}
