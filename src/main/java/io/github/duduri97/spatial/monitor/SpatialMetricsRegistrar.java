package io.github.duduri97.spatial.monitor;

import io.github.duduri97.spatial.gis.MvtVectorTileController;
import io.github.duduri97.spatial.gis.WmsTileCacheService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * Registers domain-specific Prometheus/Micrometer gauges exposed at /actuator/prometheus.
 */
@Component
public class SpatialMetricsRegistrar {

    public SpatialMetricsRegistrar(
            MeterRegistry registry,
            WmsTileCacheService tileCacheService,
            MvtVectorTileController mvtController,
            RealtimeEventStreamService streamService) {
        Gauge.builder("spatial_wms_cache_hits", tileCacheService, s -> s.getStats().hits())
                .description("Cumulative WMS tile cache hits")
                .register(registry);
        Gauge.builder("spatial_wms_singleflight_coalesced", tileCacheService, s -> s.getStats().coalescedHits())
                .description("Concurrent WMS cache misses coalesced via Singleflight")
                .register(registry);
        Gauge.builder("spatial_wms_stale_fallbacks", tileCacheService, s -> s.getStats().staleIfErrorFallbacks())
                .description("WMS stale-if-error fallbacks served during upstream outage")
                .register(registry);
        Gauge.builder("spatial_mvt_tiles_served", mvtController, MvtVectorTileController::totalMvtTilesServed)
                .description("Cumulative Mapbox Vector Tiles (.mvt) served")
                .register(registry);
        Gauge.builder("spatial_sse_active_subscribers", streamService, s -> s.getStatus().activeSubscribers())
                .description("Active zero-polling SSE subscribers")
                .register(registry);
        Gauge.builder("spatial_sse_events_replayed", streamService, s -> s.getStatus().totalReplayedEvents())
                .description("Total missed SSE events replayed via Last-Event-ID")
                .register(registry);
    }
}
