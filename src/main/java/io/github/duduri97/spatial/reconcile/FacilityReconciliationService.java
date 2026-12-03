package io.github.duduri97.spatial.reconcile;

import io.github.duduri97.spatial.monitor.RealtimeEventStreamService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Two-Stage Snapshot Reconciliation Orchestrator with default Dry-Run (mock) audit mode,
 * blast-radius circuit breakers, single-node execution guard, and SSE status broadcast.
 * Stage 1 (ZONE_CATALOG) must complete DONE before Stage 2 (EQUIPMENT_CATALOG) executes.
 */
@Service
public class FacilityReconciliationService {

    private static final int MAX_RUN_HISTORY = 50;

    public record StageOutcome(
            String stageName,
            String status,
            String haltReason,
            int registerCount,
            int updateCount,
            int stopCount,
            int restoreCount,
            int touchCount,
            int affectedRoleBindings,
            List<FacilityReconciliationPlanner.DiffItem> sampleDiffs
    ) {
    }

    public record ReconciliationRunSummary(
            long executionSn,
            boolean dryRun,
            String scenario,
            String overallStatus,
            String startedAt,
            String endedAt,
            boolean stage2ShortCircuited,
            StageOutcome stage1Zone,
            StageOutcome stage2Equipment
    ) {
    }

    private final RealtimeEventStreamService streamService;
    private final AtomicLong execSeq = new AtomicLong(1_000L);
    private final AtomicBoolean runningLock = new AtomicBoolean(false);
    private final Map<String, FacilityReconciliationPlanner.AssetRecord> localZones = new ConcurrentHashMap<>();
    private final Map<String, FacilityReconciliationPlanner.AssetRecord> localEquipments = new ConcurrentHashMap<>();
    private final Deque<ReconciliationRunSummary> history = new ArrayDeque<>(MAX_RUN_HISTORY);

    public FacilityReconciliationService(RealtimeEventStreamService streamService) {
        this.streamService = streamService;
        seedLocalBaseline();
    }

    private void seedLocalBaseline() {
        localZones.clear();
        localEquipments.clear();
        for (int z = 1; z <= 4; z++) {
            String zid = "ZONE-0" + z;
            localZones.put(zid, new FacilityReconciliationPlanner.AssetRecord(
                    zid, zid, "Cleanroom Sector " + z, "ZONE", true, "zone" + z + "@example.invalid", "v1"));
        }
        for (int i = 1; i <= 20; i++) {
            String id = String.format(Locale.ROOT, "EQ-%04d", i);
            boolean active = i != 19; // EQ-0019 starts inactive to demonstrate RESTORE
            localEquipments.put(id, new FacilityReconciliationPlanner.AssetRecord(
                    id, "ZONE-0" + ((i % 4) + 1), "Sensor Unit " + i, "TELEMETRY", active, "ops" + i + "@example.invalid", "v1"));
        }
    }

    public ReconciliationRunSummary executeCycle(boolean dryRun, String rawScenario) {
        String normalized = rawScenario == null ? "NORMAL" : rawScenario.trim().toUpperCase(Locale.ROOT);
        String scenario = switch (normalized) {
            case "EMPTY_SOURCE", "MASS_STOP" -> normalized;
            default -> "NORMAL";
        };
        long sn = execSeq.incrementAndGet();
        String startedAt = Instant.now().toString();

        if (!runningLock.compareAndSet(false, true)) {
            return new ReconciliationRunSummary(
                    sn, dryRun, scenario, "SKIPPED_LOCK_HELD", startedAt, Instant.now().toString(),
                    true, null, null);
        }

        try {
            // Read upstream snapshot OUTSIDE any local mutation transaction (single snapshot per cycle)
            List<FacilityReconciliationPlanner.AssetRecord> upstreamZones = buildSyntheticUpstreamZones(scenario);
            List<FacilityReconciliationPlanner.AssetRecord> upstreamEquip = buildSyntheticUpstreamEquipment(scenario);

            // Stage 1: Parent Zone Catalog
            FacilityReconciliationPlanner.PlanResult zonePlan =
                    FacilityReconciliationPlanner.plan(upstreamZones, new LinkedHashMap<>(localZones));
            String stage1Status = zonePlan.halted() ? "HALTED" : "DONE";
            if (!zonePlan.halted() && !dryRun) {
                applyMutations(localZones, upstreamZones, zonePlan);
            }
            StageOutcome stage1 = toOutcome("STAGE_1_ZONE_CATALOG", stage1Status, zonePlan);

            // Short-circuit Stage 2 if Stage 1 did not complete DONE
            if (!"DONE".equals(stage1Status)) {
                ReconciliationRunSummary haltedRun = new ReconciliationRunSummary(
                        sn, dryRun, scenario, "HALTED", startedAt, Instant.now().toString(),
                        true, stage1, null);
                recordHistory(haltedRun);
                streamService.publish("RECONCILE_HALTED", "WARN", "reconcile-scheduler",
                        "Stage 1 HALTED (" + scenario + ", dryRun=" + dryRun + "): " + zonePlan.haltReason());
                return haltedRun;
            }

            // Stage 2: Dependent Equipment Catalog
            FacilityReconciliationPlanner.PlanResult equipPlan =
                    FacilityReconciliationPlanner.plan(upstreamEquip, new LinkedHashMap<>(localEquipments));
            String stage2Status = equipPlan.halted() ? "HALTED" : "DONE";
            if (!equipPlan.halted() && !dryRun) {
                applyMutations(localEquipments, upstreamEquip, equipPlan);
            }
            StageOutcome stage2 = toOutcome("STAGE_2_EQUIPMENT_CATALOG", stage2Status, equipPlan);

            String overall = "DONE".equals(stage2Status) ? "DONE" : "HALTED";
            ReconciliationRunSummary summary = new ReconciliationRunSummary(
                    sn, dryRun, scenario, overall, startedAt, Instant.now().toString(),
                    false, stage1, stage2);
            recordHistory(summary);

            streamService.publish(
                    "DONE".equals(overall) ? "RECONCILE_COMPLETED" : "RECONCILE_HALTED",
                    "DONE".equals(overall) ? "INFO" : "WARN",
                    "reconcile-scheduler",
                    "Exec #" + sn + " " + overall + " (dryRun=" + dryRun + ", scenario=" + scenario
                            + ", REG=" + equipPlan.registerCount() + ", UPD=" + equipPlan.updateCount()
                            + ", STOP=" + equipPlan.stopCount() + ", TOUCH=" + equipPlan.touchCount() + ")"
            );
            return summary;
        } finally {
            runningLock.set(false);
        }
    }

    public List<ReconciliationRunSummary> listRuns() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    private void recordHistory(ReconciliationRunSummary run) {
        synchronized (history) {
            if (history.size() >= MAX_RUN_HISTORY) {
                history.pollLast();
            }
            history.addFirst(run);
        }
    }

    private static StageOutcome toOutcome(
            String stageName, String status, FacilityReconciliationPlanner.PlanResult plan) {
        List<FacilityReconciliationPlanner.DiffItem> sample = plan.items().size() > 12
                ? plan.items().subList(0, 12)
                : plan.items();
        return new StageOutcome(
                stageName,
                status,
                plan.haltReason(),
                plan.registerCount(),
                plan.updateCount(),
                plan.stopCount(),
                plan.restoreCount(),
                plan.touchCount(),
                plan.totalAffectedBindings(),
                sample
        );
    }

    private static void applyMutations(
            Map<String, FacilityReconciliationPlanner.AssetRecord> target,
            List<FacilityReconciliationPlanner.AssetRecord> upstream,
            FacilityReconciliationPlanner.PlanResult plan) {
        Map<String, FacilityReconciliationPlanner.AssetRecord> upMap = new LinkedHashMap<>();
        for (FacilityReconciliationPlanner.AssetRecord rec : upstream) {
            upMap.putIfAbsent(rec.assetId(), rec);
        }
        for (FacilityReconciliationPlanner.DiffItem item : plan.items()) {
            if (item.transition() == FacilityReconciliationPlanner.TransitionType.STOP) {
                FacilityReconciliationPlanner.AssetRecord cur = target.get(item.assetId());
                if (cur != null) {
                    target.put(cur.assetId(), new FacilityReconciliationPlanner.AssetRecord(
                            cur.assetId(), cur.zoneCode(), cur.displayName(), cur.category(), false, cur.contactEmail(), "v2"));
                }
            } else if (upMap.containsKey(item.assetId())) {
                target.put(item.assetId(), upMap.get(item.assetId()));
            }
        }
    }

    private List<FacilityReconciliationPlanner.AssetRecord> buildSyntheticUpstreamZones(String scenario) {
        if ("EMPTY_SOURCE".equals(scenario)) {
            return List.of();
        }
        List<FacilityReconciliationPlanner.AssetRecord> list = new ArrayList<>();
        for (int z = 1; z <= 4; z++) {
            String zid = "ZONE-0" + z;
            list.add(new FacilityReconciliationPlanner.AssetRecord(
                    zid, zid, "Cleanroom Sector " + z, "ZONE", true, "zone" + z + "@example.invalid", "v2"));
        }
        return list;
    }

    private List<FacilityReconciliationPlanner.AssetRecord> buildSyntheticUpstreamEquipment(String scenario) {
        if ("EMPTY_SOURCE".equals(scenario)) {
            return List.of();
        }
        List<FacilityReconciliationPlanner.AssetRecord> list = new ArrayList<>();
        if ("MASS_STOP".equals(scenario)) {
            // Only 10 of 20 remain active -> 10 STOPs (~52% > 20% cap) triggers MASS_DEACTIVATION_HALT
            for (int i = 1; i <= 10; i++) {
                String id = String.format(Locale.ROOT, "EQ-%04d", i);
                list.add(new FacilityReconciliationPlanner.AssetRecord(
                        id, "ZONE-0" + ((i % 4) + 1), "Sensor Unit " + i, "TELEMETRY", true, "ops" + i + "@example.invalid", "v2"));
            }
            return list;
        }
        // NORMAL delta: 1 REGISTER (EQ-0021), 2 UPDATE (EQ-0001 name, EQ-0002 email masked), 1 STOP (EQ-0020), 1 RESTORE (EQ-0019), rest TOUCH
        for (int i = 1; i <= 19; i++) {
            String id = String.format(Locale.ROOT, "EQ-%04d", i);
            String name = (i == 1) ? "Sensor Unit 1 (Calibrated)" : "Sensor Unit " + i;
            String email = (i == 2) ? "new-ops2@example.invalid" : "ops" + i + "@example.invalid";
            list.add(new FacilityReconciliationPlanner.AssetRecord(
                    id, "ZONE-0" + ((i % 4) + 1), name, "TELEMETRY", true, email, "v2"));
        }
        list.add(new FacilityReconciliationPlanner.AssetRecord(
                "EQ-0021", "ZONE-01", "Sensor Unit 21 (New)", "TELEMETRY", true, "ops21@example.invalid", "v2"));
        return list;
    }
}
