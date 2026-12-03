package io.github.duduri97.spatial.reconcile;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Opt-in cron scheduler for master-data reconciliation (disabled by default unless
 * `spatial.reconcile.scheduler.enabled=true`). Defaults to `dryRun=true` for safe rollout.
 */
@Component
@ConditionalOnProperty(name = "spatial.reconcile.scheduler.enabled", havingValue = "true", matchIfMissing = false)
public class FacilityReconciliationScheduler {

    private final FacilityReconciliationService service;
    private final boolean dryRun;

    public FacilityReconciliationScheduler(
            FacilityReconciliationService service,
            @Value("${spatial.reconcile.scheduler.dry-run:true}") boolean dryRun) {
        this.service = service;
        this.dryRun = dryRun;
    }

    @Scheduled(
            cron = "${spatial.reconcile.scheduler.cron:0 15 3 * * *}",
            zone = "${spatial.reconcile.scheduler.zone:Asia/Seoul}"
    )
    public void runScheduledReconciliation() {
        service.executeCycle(dryRun, "NORMAL");
    }
}
