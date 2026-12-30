package io.github.duduri97.spatial.gis;

import org.springframework.stereotype.Service;

/**
 * Pure-Java coordinate transformation service supporting:
 * - EPSG:4326 (WGS84 Geographic lon/lat & OGC CRS84)
 * - EPSG:3857 (Web Mercator)
 * - EPSG:5179 (Korea 2000 / Unified CS — Transverse Mercator on GRS80)
 * - EPSG:5186 (Korea 2000 / Central Belt 2010 — Transverse Mercator on GRS80)
 * Plus Relative-to-Center (RTC) local-origin 3D coordinate conversion to prevent WebGL float32 vertex jitter.
 */
@Service
public class CoordinateTransformService {

    private static final double WGS84_R = 6378137.0;

    // GRS80 ellipsoid parameters for EPSG:5179 & EPSG:5186
    private static final double GRS80_A = 6378137.0;
    private static final double GRS80_F = 1.0 / 298.257222101;
    private static final double GRS80_E2 = 2 * GRS80_F - GRS80_F * GRS80_F;
    private static final double GRS80_EP2 = GRS80_E2 / (1.0 - GRS80_E2);

    private record TmSpec(double k0, double lat0Rad, double lon0Rad, double falseEasting, double falseNorthing) {}

    private static final TmSpec SPEC_5179 = new TmSpec(
            0.9996, Math.toRadians(38.0), Math.toRadians(127.5), 1_000_000.0, 2_000_000.0);
    private static final TmSpec SPEC_5186 = new TmSpec(
            1.0, Math.toRadians(38.0), Math.toRadians(127.0), 200_000.0, 600_000.0);

    public record Point2D(double x, double y, String crs) {}

    public record LocalOriginResult(
            String crs,
            double anchorProjectedX,
            double anchorProjectedY,
            double projectedX,
            double projectedY,
            double lx,
            double ly,
            double lz,
            double directFloat32WorstStepMm,
            double rtcFloat32WorstStepMm
    ) {}

    public Point2D transform(double x, double y, String fromCrs, String toCrs) {
        if (!Double.isFinite(x) || !Double.isFinite(y)) {
            throw new IllegalArgumentException("Coordinates must be finite numbers");
        }
        String from = normalizeCrs(fromCrs);
        String to = normalizeCrs(toCrs);
        if (from.equals(to)) {
            return new Point2D(x, y, to);
        }

        double[] wgs84 = toWgs84(x, y, from);
        double[] target = fromWgs84(wgs84[0], wgs84[1], to);
        // Six decimals of a degree are up to 5.6 cm apart, eight are half a millimetre. Metres keep six.
        return "EPSG:4326".equals(to)
                ? new Point2D(round8(target[0]), round8(target[1]), to)
                : new Point2D(round6(target[0]), round6(target[1]), to);
    }

    /**
     * Converts WGS84 (lon, lat, elevation) into Relative-to-Center (RTC) 3D local coordinates (lx, ly, lz)
     * anchored at (anchorLon, anchorLat) in a projected meter CRS, and quantifies WebGL float32 precision step.
     */
    public LocalOriginResult toLocalOrigin(
            double lon,
            double lat,
            double elevation,
            double anchorLon,
            double anchorLat,
            String projectedCrs) {
        validateLonLat(lon, lat);
        validateLonLat(anchorLon, anchorLat);
        if (!Double.isFinite(elevation)) {
            throw new IllegalArgumentException("Elevation must be finite");
        }
        String crs = normalizeCrs(projectedCrs);
        if ("EPSG:4326".equals(crs)) {
            throw new IllegalArgumentException(
                    "Local-origin 3D transform requires a projected meter CRS (EPSG:3857, EPSG:5179, or EPSG:5186)");
        }

        double[] anchorProj = fromWgs84(anchorLon, anchorLat, crs);
        double[] targetProj = fromWgs84(lon, lat, crs);

        double dx = targetProj[0] - anchorProj[0];
        double dy = targetProj[1] - anchorProj[1];
        // Three.js right-handed local space: +X = East, +Y = Up (elevation), -Z = North
        double lx = round4(dx);
        double ly = round4(elevation);
        double lz = round4(-dy);

        double directStepMeters = Math.max(Math.ulp((float) targetProj[0]), Math.ulp((float) targetProj[1]));
        double rtcStepMeters = Math.max(1e-6, Math.max(Math.ulp((float) lx), Math.ulp((float) lz)));

        return new LocalOriginResult(
                crs,
                round4(anchorProj[0]),
                round4(anchorProj[1]),
                round4(targetProj[0]),
                round4(targetProj[1]),
                lx,
                ly,
                lz,
                round4(directStepMeters * 1000.0),
                round6(rtcStepMeters * 1000.0)
        );
    }

    public double haversineMeters(double lon1, double lat1, double lon2, double lat2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(rLat1) * Math.cos(rLat2) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2.0 * 6371000.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }

    /**
     * A flat plane in true metres around one point (transverse Mercator with scale 1 on its own meridian).
     * Areas on it are off by about 0.0001% within 10 km of the point and 0.01% within 100 km.
     */
    public LocalPlane planeAt(double lon, double lat) {
        validateLonLat(lon, lat);
        return new LocalPlane(new TmSpec(1.0, Math.toRadians(lat), Math.toRadians(lon), 0.0, 0.0));
    }

    public final class LocalPlane {

        private final TmSpec spec;

        private LocalPlane(TmSpec spec) {
            this.spec = spec;
        }

        /** Longitude and latitude to metres east and north of the point. */
        public double[] toMeters(double lon, double lat) {
            return wgs84ToTm(lon, lat, spec);
        }

        public double[] toLonLat(double x, double y) {
            return tmToWgs84(x, y, spec);
        }
    }

    public String normalizeCrs(String crs) {
        if (crs == null) {
            throw new IllegalArgumentException("CRS must not be null");
        }
        String trimmed = crs.trim();
        if (trimmed.startsWith("<") && trimmed.endsWith(">")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        String upper = trimmed.toUpperCase();
        return switch (upper) {
            case "EPSG:4326", "4326", "WGS84", "CRS84",
                 "HTTP://WWW.OPENGIS.NET/DEF/CRS/OGC/1.3/CRS84",
                 "HTTP://WWW.OPENGIS.NET/DEF/CRS/EPSG/0/4326" -> "EPSG:4326";
            case "EPSG:3857", "3857",
                 "HTTP://WWW.OPENGIS.NET/DEF/CRS/EPSG/0/3857" -> "EPSG:3857";
            case "EPSG:5179", "5179", "UTM-K",
                 "HTTP://WWW.OPENGIS.NET/DEF/CRS/EPSG/0/5179" -> "EPSG:5179";
            case "EPSG:5186", "5186",
                 "HTTP://WWW.OPENGIS.NET/DEF/CRS/EPSG/0/5186" -> "EPSG:5186";
            default -> throw new IllegalArgumentException(
                    "Unsupported CRS: " + crs + " (supported: EPSG:4326, EPSG:3857, EPSG:5179, EPSG:5186)");
        };
    }

    public String toOgcCrsHeader(String normalizedCrs) {
        String code = normalizeCrs(normalizedCrs).substring("EPSG:".length());
        return "<http://www.opengis.net/def/crs/EPSG/0/" + code + ">";
    }

    private void validateLonLat(double lon, double lat) {
        if (!Double.isFinite(lon) || !Double.isFinite(lat) || lon < -180.0 || lon > 180.0 || lat < -85.0511 || lat > 85.0511) {
            throw new IllegalArgumentException("Longitude/latitude out of valid projection bounds");
        }
    }

    private double[] toWgs84(double x, double y, String from) {
        return switch (from) {
            case "EPSG:4326" -> new double[]{x, y};
            case "EPSG:3857" -> webMercatorToWgs84(x, y);
            case "EPSG:5179" -> tmToWgs84(x, y, SPEC_5179);
            case "EPSG:5186" -> tmToWgs84(x, y, SPEC_5186);
            default -> throw new IllegalArgumentException("Unsupported CRS: " + from);
        };
    }

    private double[] fromWgs84(double lon, double lat, String to) {
        return switch (to) {
            case "EPSG:4326" -> new double[]{lon, lat};
            case "EPSG:3857" -> wgs84ToWebMercator(lon, lat);
            case "EPSG:5179" -> wgs84ToTm(lon, lat, SPEC_5179);
            case "EPSG:5186" -> wgs84ToTm(lon, lat, SPEC_5186);
            default -> throw new IllegalArgumentException("Unsupported CRS: " + to);
        };
    }

    private double[] wgs84ToWebMercator(double lon, double lat) {
        double x = WGS84_R * Math.toRadians(lon);
        double y = WGS84_R * Math.log(Math.tan(Math.PI / 4.0 + Math.toRadians(lat) / 2.0));
        return new double[]{x, y};
    }

    private double[] webMercatorToWgs84(double x, double y) {
        double lon = Math.toDegrees(x / WGS84_R);
        double lat = Math.toDegrees(2.0 * Math.atan(Math.exp(y / WGS84_R)) - Math.PI / 2.0);
        return new double[]{lon, lat};
    }

    private double[] wgs84ToTm(double lonDeg, double latDeg, TmSpec spec) {
        double phi = Math.toRadians(latDeg);
        double lam = Math.toRadians(lonDeg);
        double sinPhi = Math.sin(phi);
        double cosPhi = Math.cos(phi);
        double tanPhi = Math.tan(phi);

        double n = GRS80_A / Math.sqrt(1.0 - GRS80_E2 * sinPhi * sinPhi);
        double t = tanPhi * tanPhi;
        double c = GRS80_EP2 * cosPhi * cosPhi;
        double a = cosPhi * (lam - spec.lon0Rad());

        double m = meridionalArc(phi);
        double m0 = meridionalArc(spec.lat0Rad());

        double x = spec.falseEasting() + spec.k0() * n * (
                a
                + (1.0 - t + c) * Math.pow(a, 3) / 6.0
                + (5.0 - 18.0 * t + t * t + 72.0 * c - 58.0 * GRS80_EP2) * Math.pow(a, 5) / 120.0
        );
        double y = spec.falseNorthing() + spec.k0() * (
                m - m0 + n * tanPhi * (
                        a * a / 2.0
                        + (5.0 - t + 9.0 * c + 4.0 * c * c) * Math.pow(a, 4) / 24.0
                        + (61.0 - 58.0 * t + t * t + 600.0 * c - 330.0 * GRS80_EP2) * Math.pow(a, 6) / 720.0
                )
        );
        return new double[]{x, y};
    }

    private double[] tmToWgs84(double x, double y, TmSpec spec) {
        double m0 = meridionalArc(spec.lat0Rad());
        double m = m0 + (y - spec.falseNorthing()) / spec.k0();
        double mu = m / (GRS80_A * (1.0 - GRS80_E2 / 4.0 - 3.0 * GRS80_E2 * GRS80_E2 / 64.0
                - 5.0 * Math.pow(GRS80_E2, 3) / 256.0));

        double e1 = (1.0 - Math.sqrt(1.0 - GRS80_E2)) / (1.0 + Math.sqrt(1.0 - GRS80_E2));
        double phi1 = mu
                + (3.0 * e1 / 2.0 - 27.0 * Math.pow(e1, 3) / 32.0) * Math.sin(2.0 * mu)
                + (21.0 * e1 * e1 / 16.0 - 55.0 * Math.pow(e1, 4) / 32.0) * Math.sin(4.0 * mu)
                + (151.0 * Math.pow(e1, 3) / 96.0) * Math.sin(6.0 * mu)
                + (1097.0 * Math.pow(e1, 4) / 512.0) * Math.sin(8.0 * mu);

        double sinPhi1 = Math.sin(phi1);
        double cosPhi1 = Math.cos(phi1);
        double tanPhi1 = Math.tan(phi1);

        double n1 = GRS80_A / Math.sqrt(1.0 - GRS80_E2 * sinPhi1 * sinPhi1);
        double t1 = tanPhi1 * tanPhi1;
        double c1 = GRS80_EP2 * cosPhi1 * cosPhi1;
        double r1 = GRS80_A * (1.0 - GRS80_E2) / Math.pow(1.0 - GRS80_E2 * sinPhi1 * sinPhi1, 1.5);
        double d = (x - spec.falseEasting()) / (n1 * spec.k0());

        double lat = phi1 - (n1 * tanPhi1 / r1) * (
                d * d / 2.0
                - (5.0 + 3.0 * t1 + 10.0 * c1 - 4.0 * c1 * c1 - 9.0 * GRS80_EP2) * Math.pow(d, 4) / 24.0
                + (61.0 + 90.0 * t1 + 298.0 * c1 + 45.0 * t1 * t1 - 252.0 * GRS80_EP2 - 3.0 * c1 * c1) * Math.pow(d, 6) / 720.0
        );
        double lon = spec.lon0Rad() + (
                d
                - (1.0 + 2.0 * t1 + c1) * Math.pow(d, 3) / 6.0
                + (5.0 - 2.0 * c1 + 28.0 * t1 - 3.0 * c1 * c1 + 8.0 * GRS80_EP2 + 24.0 * t1 * t1) * Math.pow(d, 5) / 120.0
        ) / cosPhi1;

        return new double[]{Math.toDegrees(lon), Math.toDegrees(lat)};
    }

    private double meridionalArc(double phi) {
        return GRS80_A * (
                (1.0 - GRS80_E2 / 4.0 - 3.0 * GRS80_E2 * GRS80_E2 / 64.0 - 5.0 * Math.pow(GRS80_E2, 3) / 256.0) * phi
                - (3.0 * GRS80_E2 / 8.0 + 3.0 * GRS80_E2 * GRS80_E2 / 32.0 + 45.0 * Math.pow(GRS80_E2, 3) / 1024.0) * Math.sin(2.0 * phi)
                + (15.0 * GRS80_E2 * GRS80_E2 / 256.0 + 45.0 * Math.pow(GRS80_E2, 3) / 1024.0) * Math.sin(4.0 * phi)
                - (35.0 * Math.pow(GRS80_E2, 3) / 3072.0) * Math.sin(6.0 * phi)
        );
    }

    private double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    private double round8(double v) {
        return Math.round(v * 100_000_000.0) / 100_000_000.0;
    }
}
