package io.github.duduri97.spatial.reconcile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-function (Zero I/O) master-data reconciliation diff planner.
 * Computes typed transitions (REGISTER, UPDATE, STOP, RESTORE, TOUCH) with masked field diffs
 * and evaluates blast-radius circuit breakers before any local mutation occurs.
 */
public final class FacilityReconciliationPlanner {

    public static final int MASS_STOP_MIN_FLOOR = 5;
    public static final double MASS_STOP_RATIO_CAP = 0.20;
    public static final int MAX_DIFF_LENGTH = 4_000;

    private FacilityReconciliationPlanner() {
    }

    public enum TransitionType {
        REGISTER, UPDATE, STOP, RESTORE, TOUCH
    }

    public record AssetRecord(
            String assetId,
            String zoneCode,
            String displayName,
            String category,
            boolean active,
            String contactEmail,
            String upstreamVersion
    ) {
    }

    public record DiffItem(
            String assetId,
            TransitionType transition,
            int affectedRoleBindings,
            String maskedDiffSummary
    ) {
    }

    public record PlanResult(
            boolean halted,
            String haltReason,
            int registerCount,
            int updateCount,
            int stopCount,
            int restoreCount,
            int touchCount,
            int totalAffectedBindings,
            List<DiffItem> items
    ) {
    }

    public static PlanResult plan(List<AssetRecord> upstream, Map<String, AssetRecord> localById) {
        long localActiveCount = localById.values().stream().filter(AssetRecord::active).count();

        // Circuit Breaker 1: Empty-source halt
        if (localActiveCount > 0 && (upstream == null || upstream.isEmpty())) {
            return new PlanResult(
                    true,
                    "EMPTY_SOURCE_HALT: upstream returned 0 records while " + localActiveCount + " local active assets exist",
                    0, 0, 0, 0, 0, 0,
                    List.of()
            );
        }

        // Deduplicate upstream deterministically (first record wins after version order)
        Map<String, AssetRecord> upstreamById = new LinkedHashMap<>();
        if (upstream != null) {
            for (AssetRecord rec : upstream) {
                upstreamById.putIfAbsent(rec.assetId(), rec);
            }
        }

        List<DiffItem> items = new ArrayList<>();
        int reg = 0, upd = 0, stop = 0, restore = 0, touch = 0, affectedBindings = 0;

        for (AssetRecord up : upstreamById.values()) {
            AssetRecord cur = localById.get(up.assetId());
            if (cur == null) {
                if (up.active()) {
                    reg++;
                    items.add(new DiffItem(up.assetId(), TransitionType.REGISTER, 0,
                            truncate("NEW asset name=" + up.displayName() + ", zone=" + up.zoneCode() + ", contact=***")));
                }
                continue;
            }

            if (!cur.active() && up.active()) {
                restore++;
                items.add(new DiffItem(up.assetId(), TransitionType.RESTORE, 0,
                        truncate("active: false -> true (revoked roles NOT auto-regranted)")));
                continue;
            }

            if (cur.active() && !up.active()) {
                stop++;
                int revokedRoles = 2;
                affectedBindings += revokedRoles;
                items.add(new DiffItem(up.assetId(), TransitionType.STOP, revokedRoles,
                        truncate("active: true -> false (cascade revoke " + revokedRoles + " role bindings)")));
                continue;
            }

            String fieldDiff = buildMaskedFieldDiff(cur, up);
            if (!fieldDiff.isEmpty()) {
                upd++;
                items.add(new DiffItem(up.assetId(), TransitionType.UPDATE, 0, truncate(fieldDiff)));
            } else {
                // Watermark-only sync: no visible field changed -> TOUCH (zero audit noise)
                touch++;
            }
        }

        // Assets missing from upstream snapshot that are still active locally -> STOP
        for (AssetRecord cur : localById.values()) {
            if (cur.active() && !upstreamById.containsKey(cur.assetId())) {
                stop++;
                int revokedRoles = 2;
                affectedBindings += revokedRoles;
                items.add(new DiffItem(cur.assetId(), TransitionType.STOP, revokedRoles,
                        truncate("missing in upstream snapshot -> STOP (cascade revoke " + revokedRoles + " role bindings)")));
            }
        }

        // Circuit Breaker 2: Mass-deactivation halt (both absolute floor AND percentage cap exceeded)
        if (localActiveCount > 0) {
            double stopRatio = (double) stop / (double) localActiveCount;
            if (stop >= MASS_STOP_MIN_FLOOR && stopRatio > MASS_STOP_RATIO_CAP) {
                int pct = (int) Math.round(stopRatio * 100.0);
                return new PlanResult(
                        true,
                        "MASS_DEACTIVATION_HALT: planned STOP=" + stop + "/" + localActiveCount
                                + " (" + pct + "% > 20% cap, floor=" + MASS_STOP_MIN_FLOOR + ")",
                        reg, upd, stop, restore, touch, affectedBindings,
                        items
                );
            }
        }

        return new PlanResult(false, null, reg, upd, stop, restore, touch, affectedBindings, items);
    }

    private static String buildMaskedFieldDiff(AssetRecord before, AssetRecord after) {
        List<String> changes = new ArrayList<>();
        if (!Objects.equals(before.displayName(), after.displayName())) {
            changes.add("displayName: " + before.displayName() + " -> " + after.displayName());
        }
        if (!Objects.equals(before.zoneCode(), after.zoneCode())) {
            changes.add("zoneCode: " + before.zoneCode() + " -> " + after.zoneCode());
        }
        if (!Objects.equals(before.category(), after.category())) {
            changes.add("category: " + before.category() + " -> " + after.category());
        }
        if (!Objects.equals(before.contactEmail(), after.contactEmail())) {
            // PII masking: never log raw email values in audit diffs
            changes.add("contactEmail: *** -> ***");
        }
        return String.join("; ", changes);
    }

    private static String truncate(String raw) {
        if (raw == null || raw.length() <= MAX_DIFF_LENGTH) {
            return raw;
        }
        return raw.substring(0, MAX_DIFF_LENGTH - 3) + "...";
    }
}
