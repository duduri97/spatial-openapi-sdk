package io.github.duduri97.spatial.gis;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Computes subsurface utility cross-sections (2D chainage/depth profile & excavation clearance risk)
 * in Korea Central Belt 2010 (EPSG:5186) planar meters from WGS84 section endpoints.
 */
@Service
public class SubsurfaceCorridorService {

    private static final double SAFETY_CLEARANCE_THRESHOLD_METERS = 0.80;

    private final CoordinateTransformService transformService;
    private final List<UtilityCorridor> corridors;

    public SubsurfaceCorridorService(CoordinateTransformService transformService) {
        this.transformService = transformService;
        this.corridors = buildSyntheticCorridors();
    }

    public record CorridorWaypoint(double lon, double lat, double depthMeters) {}

    public record UtilityCorridor(
            String id,
            String utilityType,
            String label,
            int diameterMm,
            String material,
            String colorHex,
            List<CorridorWaypoint> waypoints
    ) {}

    public record CrossSectionRequest(
            double startLon,
            double startLat,
            double endLon,
            double endLat,
            Double excavationDepthMeters
    ) {}

    public record IntersectedPipeHit(
            String corridorId,
            String utilityType,
            String label,
            int diameterMm,
            String colorHex,
            double lon,
            double lat,
            double chainageMeters,
            double centerDepthMeters,
            double crownDepthMeters,
            double invertDepthMeters,
            double clearanceFromExcavationMeters,
            String riskLevel
    ) {}

    public record CrossSectionReport(
            String calculationCrs,
            double sectionLengthMeters,
            double naiveWebMercatorLengthMeters,
            double lengthDistortionPercentPrevented,
            double excavationDepthMeters,
            double safetyClearanceThresholdMeters,
            int totalIntersections,
            int warningOrCriticalCount,
            Double minClearanceFromExcavationMeters,
            Double minPipeToPipeClearanceMeters,
            List<IntersectedPipeHit> hits
    ) {}

    public List<UtilityCorridor> listCorridors() {
        return corridors;
    }

    public CrossSectionReport analyzeCrossSection(CrossSectionRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Cross-section request body is required");
        }
        validateSeoulCorridorLonLat(req.startLon(), req.startLat(), "start");
        validateSeoulCorridorLonLat(req.endLon(), req.endLat(), "end");

        if (req.excavationDepthMeters() != null
                && (!Double.isFinite(req.excavationDepthMeters()) || req.excavationDepthMeters() <= 0.0)) {
            throw new IllegalArgumentException("excavationDepthMeters must be a positive finite number");
        }
        double excavationDepth = clamp(
                req.excavationDepthMeters() == null ? 1.80 : req.excavationDepthMeters(),
                0.30,
                12.00
        );

        var start5186 = transformService.transform(req.startLon(), req.startLat(), "EPSG:4326", "EPSG:5186");
        var end5186 = transformService.transform(req.endLon(), req.endLat(), "EPSG:4326", "EPSG:5186");
        double sectionLength = Math.hypot(end5186.x() - start5186.x(), end5186.y() - start5186.y());
        if (sectionLength < 0.5) {
            throw new IllegalArgumentException("Section line must be at least 0.5 meters long");
        }

        var start3857 = transformService.transform(req.startLon(), req.startLat(), "EPSG:4326", "EPSG:3857");
        var end3857 = transformService.transform(req.endLon(), req.endLat(), "EPSG:4326", "EPSG:3857");
        double naive3857Length = Math.hypot(end3857.x() - start3857.x(), end3857.y() - start3857.y());
        double distortionPct = ((naive3857Length - sectionLength) / sectionLength) * 100.0;

        List<IntersectedPipeHit> hits = new ArrayList<>();
        for (UtilityCorridor corridor : corridors) {
            List<CorridorWaypoint> pts = corridor.waypoints();
            for (int i = 0; i < pts.size() - 1; i++) {
                CorridorWaypoint p1 = pts.get(i);
                CorridorWaypoint p2 = pts.get(i + 1);
                var c1 = transformService.transform(p1.lon(), p1.lat(), "EPSG:4326", "EPSG:5186");
                var c2 = transformService.transform(p2.lon(), p2.lat(), "EPSG:4326", "EPSG:5186");

                double[] tu = intersectSegments(
                        start5186.x(), start5186.y(), end5186.x(), end5186.y(),
                        c1.x(), c1.y(), c2.x(), c2.y()
                );
                if (tu == null) {
                    continue;
                }
                double t = tu[0];
                double u = tu[1];
                double hitX = start5186.x() + t * (end5186.x() - start5186.x());
                double hitY = start5186.y() + t * (end5186.y() - start5186.y());

                // Deduplicate shared vertex hits on multi-segment polylines
                double chainage = round2(t * sectionLength);
                boolean duplicate = hits.stream().anyMatch(existing ->
                        existing.corridorId().equals(corridor.id())
                                && Math.abs(existing.chainageMeters() - chainage) < 0.05);
                if (duplicate) {
                    continue;
                }

                var hitWgs84 = transformService.transform(hitX, hitY, "EPSG:5186", "EPSG:4326");
                double centerDepth = p1.depthMeters() + u * (p2.depthMeters() - p1.depthMeters());
                double radiusMeters = (corridor.diameterMm() / 1000.0) / 2.0;
                double crownDepth = centerDepth - radiusMeters;
                double invertDepth = centerDepth + radiusMeters;
                double clearance = round2(crownDepth - excavationDepth);

                String riskLevel;
                if (clearance <= 0.0) {
                    riskLevel = "CRITICAL_STRIKE";
                } else if (clearance < SAFETY_CLEARANCE_THRESHOLD_METERS) {
                    riskLevel = "WARNING_CLEARANCE";
                } else {
                    riskLevel = "SAFE";
                }

                hits.add(new IntersectedPipeHit(
                        corridor.id(),
                        corridor.utilityType(),
                        corridor.label(),
                        corridor.diameterMm(),
                        corridor.colorHex(),
                        round6(hitWgs84.x()),
                        round6(hitWgs84.y()),
                        chainage,
                        round2(centerDepth),
                        round2(crownDepth),
                        round2(invertDepth),
                        clearance,
                        riskLevel
                ));
            }
        }

        hits.sort(Comparator.comparingDouble(IntersectedPipeHit::chainageMeters));

        int riskCount = (int) hits.stream()
                .filter(h -> !"SAFE".equals(h.riskLevel()))
                .count();
        Double minExcavationClearance = hits.stream()
                .map(IntersectedPipeHit::clearanceFromExcavationMeters)
                .min(Double::compare)
                .orElse(null);

        Double minPipeSeparation = computeMinPipeSeparation(hits);

        return new CrossSectionReport(
                "EPSG:5186",
                round2(sectionLength),
                round2(naive3857Length),
                round2(distortionPct),
                round2(excavationDepth),
                SAFETY_CLEARANCE_THRESHOLD_METERS,
                hits.size(),
                riskCount,
                minExcavationClearance,
                minPipeSeparation,
                hits
        );
    }

    private Double computeMinPipeSeparation(List<IntersectedPipeHit> hits) {
        if (hits.size() < 2) {
            return null;
        }
        double minSep = Double.MAX_VALUE;
        for (int i = 0; i < hits.size(); i++) {
            for (int j = i + 1; j < hits.size(); j++) {
                IntersectedPipeHit a = hits.get(i);
                IntersectedPipeHit b = hits.get(j);
                double dx = a.chainageMeters() - b.chainageMeters();
                double dy = a.centerDepthMeters() - b.centerDepthMeters();
                double centerDist = Math.hypot(dx, dy);
                double wallDist = Math.max(0.0, centerDist - ((a.diameterMm() + b.diameterMm()) / 2000.0));
                if (wallDist < minSep) {
                    minSep = wallDist;
                }
            }
        }
        return round2(minSep);
    }

    /**
     * Exact 2D segment intersection in planar meters. Returns [t, u] in [0, 1] or null if non-intersecting/parallel.
     */
    static double[] intersectSegments(
            double ax, double ay, double bx, double by,
            double cx, double cy, double dx, double dy) {
        double rX = bx - ax;
        double rY = by - ay;
        double sX = dx - cx;
        double sY = dy - cy;
        double denom = rX * sY - rY * sX;
        if (Math.abs(denom) < 1e-9) {
            return null;
        }
        double qpX = cx - ax;
        double qpY = cy - ay;
        double t = (qpX * sY - qpY * sX) / denom;
        double u = (qpX * rY - qpY * rX) / denom;
        double eps = 1e-7;
        if (t >= -eps && t <= 1.0 + eps && u >= -eps && u <= 1.0 + eps) {
            return new double[]{clamp(t, 0.0, 1.0), clamp(u, 0.0, 1.0)};
        }
        return null;
    }

    private static void validateSeoulCorridorLonLat(double lon, double lat, String field) {
        if (!Double.isFinite(lon) || !Double.isFinite(lat)
                || lon < 124.0 || lon > 132.0 || lat < 33.0 || lat > 39.0) {
            throw new IllegalArgumentException("Invalid Korea WGS84 coordinate for " + field + " endpoint");
        }
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    private static List<UtilityCorridor> buildSyntheticCorridors() {
        return List.of(
                new UtilityCorridor(
                        "WATER-MAIN-800", "WATER", "광역 상수송수관 (D800)", 800, "DUCTILE_IRON", "#38bdf8",
                        List.of(
                                new CorridorWaypoint(126.9718, 37.5698, 1.65),
                                new CorridorWaypoint(126.9780, 37.5668, 1.80),
                                new CorridorWaypoint(126.9842, 37.5634, 1.95)
                        )
                ),
                new UtilityCorridor(
                        "POWER-HV-154", "POWER", "154kV 지중전력구 (D1100)", 1100, "REINFORCED_CONCRETE", "#f59e0b",
                        List.of(
                                new CorridorWaypoint(126.9722, 37.5628, 3.10),
                                new CorridorWaypoint(126.9778, 37.5664, 2.95),
                                new CorridorWaypoint(126.9838, 37.5702, 2.80)
                        )
                ),
                new UtilityCorridor(
                        "TELECOM-OPT-300", "TELECOM", "기간망 광통신관로 (D300)", 300, "HDPE", "#a855f7",
                        List.of(
                                new CorridorWaypoint(126.9715, 37.5669, 1.10),
                                new CorridorWaypoint(126.9782, 37.5669, 1.18),
                                new CorridorWaypoint(126.9845, 37.5669, 1.22)
                        )
                ),
                new UtilityCorridor(
                        "HEAT-DIST-600", "HEAT", "지역난방 열수송관 (D600)", 600, "PRE_INSULATED_STEEL", "#ef4444",
                        List.of(
                                new CorridorWaypoint(126.9756, 37.5712, 2.25),
                                new CorridorWaypoint(126.9776, 37.5665, 2.35),
                                new CorridorWaypoint(126.9798, 37.5618, 2.20)
                        )
                ),
                new UtilityCorridor(
                        "WATER-BRANCH-400", "WATER", "구역 배수지관 (D400)", 400, "PE100", "#22d3ee",
                        List.of(
                                new CorridorWaypoint(126.9742, 37.5708, 1.45),
                                new CorridorWaypoint(126.9792, 37.5658, 1.55),
                                new CorridorWaypoint(126.9832, 37.5624, 1.60)
                        )
                ),
                new UtilityCorridor(
                        "POWER-DIST-450", "POWER", "22.9kV 배전관로 (D450)", 450, "PVC_CONDUIT", "#fbbf24",
                        List.of(
                                new CorridorWaypoint(126.9726, 37.5652, 1.90),
                                new CorridorWaypoint(126.9785, 37.5678, 2.02),
                                new CorridorWaypoint(126.9840, 37.5692, 1.95)
                        )
                )
        );
    }
}
