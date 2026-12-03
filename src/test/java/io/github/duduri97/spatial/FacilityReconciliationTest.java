package io.github.duduri97.spatial;

import io.github.duduri97.spatial.reconcile.FacilityReconciliationPlanner;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class FacilityReconciliationTest {

    @Autowired
    private MockMvc mockMvc;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void purePlannerEmitsTypedTransitionsMasksPiiAndSeparatesTouchFromUpdate() {
        Map<String, FacilityReconciliationPlanner.AssetRecord> local = Map.of(
                "A-1", new FacilityReconciliationPlanner.AssetRecord("A-1", "Z1", "Pump 1", "PUMP", true, "a1@example.invalid", "v1"),
                "A-2", new FacilityReconciliationPlanner.AssetRecord("A-2", "Z1", "Pump 2", "PUMP", true, "a2@example.invalid", "v1"),
                "A-3", new FacilityReconciliationPlanner.AssetRecord("A-3", "Z1", "Pump 3", "PUMP", false, "a3@example.invalid", "v1")
        );
        List<FacilityReconciliationPlanner.AssetRecord> upstream = List.of(
                new FacilityReconciliationPlanner.AssetRecord("A-1", "Z1", "Pump 1", "PUMP", true, "a1@example.invalid", "v2"), // TOUCH
                new FacilityReconciliationPlanner.AssetRecord("A-2", "Z1", "Pump 2", "PUMP", true, "secret-new@example.invalid", "v2"), // UPDATE (masked)
                new FacilityReconciliationPlanner.AssetRecord("A-3", "Z1", "Pump 3", "PUMP", true, "a3@example.invalid", "v2"), // RESTORE
                new FacilityReconciliationPlanner.AssetRecord("A-4", "Z2", "Pump 4", "PUMP", true, "a4@example.invalid", "v2")  // REGISTER
        );

        FacilityReconciliationPlanner.PlanResult plan = FacilityReconciliationPlanner.plan(upstream, local);
        assertThat(plan.halted()).isFalse();
        assertThat(plan.touchCount()).isEqualTo(1);
        assertThat(plan.updateCount()).isEqualTo(1);
        assertThat(plan.restoreCount()).isEqualTo(1);
        assertThat(plan.registerCount()).isEqualTo(1);
        assertThat(plan.items().stream().noneMatch(i -> i.maskedDiffSummary().contains("secret-new@example.invalid"))).isTrue();
    }

    @Test
    void orchestratorEnforcesDryRunNormalAndBothCircuitBreakers() throws Exception {
        // 1. Normal Dry-Run
        MvcResult normalRes = mockMvc.perform(post("/api/v1/reconcile/run")
                        .param("dryRun", "true").param("scenario", "NORMAL"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode normal = mapper.readTree(normalRes.getResponse().getContentAsString());
        assertThat(normal.get("overallStatus").asString()).isEqualTo("DONE");
        assertThat(normal.get("stage2ShortCircuited").asBoolean()).isFalse();
        assertThat(normal.get("stage2Equipment").get("registerCount").asInt()).isEqualTo(1);
        assertThat(normal.get("stage2Equipment").get("updateCount").asInt()).isEqualTo(2);
        assertThat(normal.get("stage2Equipment").get("stopCount").asInt()).isEqualTo(1);
        assertThat(normal.get("stage2Equipment").get("restoreCount").asInt()).isEqualTo(1);
        assertThat(normal.get("stage2Equipment").get("touchCount").asInt()).isEqualTo(16);

        // 2. Empty-Source Circuit Breaker (short-circuits Stage 2)
        MvcResult emptyRes = mockMvc.perform(post("/api/v1/reconcile/run")
                        .param("dryRun", "false").param("scenario", "EMPTY_SOURCE"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode empty = mapper.readTree(emptyRes.getResponse().getContentAsString());
        assertThat(empty.get("overallStatus").asString()).isEqualTo("HALTED");
        assertThat(empty.get("stage2ShortCircuited").asBoolean()).isTrue();
        assertThat(empty.get("stage1Zone").get("haltReason").asString()).contains("EMPTY_SOURCE_HALT");

        // 3. Mass-Deactivation (>20%) Circuit Breaker
        MvcResult massRes = mockMvc.perform(post("/api/v1/reconcile/run")
                        .param("dryRun", "false").param("scenario", "MASS_STOP"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode mass = mapper.readTree(massRes.getResponse().getContentAsString());
        assertThat(mass.get("overallStatus").asString()).isEqualTo("HALTED");
        assertThat(mass.get("stage2Equipment").get("haltReason").asString()).contains("MASS_DEACTIVATION_HALT");

        // 4. Audit runs list records all 3 executions
        MvcResult listRes = mockMvc.perform(get("/api/v1/reconcile/runs"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(mapper.readTree(listRes.getResponse().getContentAsString()).size()).isGreaterThanOrEqualTo(3);
    }
}
