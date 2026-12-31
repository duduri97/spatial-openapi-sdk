package io.github.duduri97.spatial.gis;

import java.util.Optional;

/**
 * A rectangle of a map in some CRS, shown on width x height pixels.
 * Every position is converted on its own. Only the corners would not do: between them, longitude and latitude
 * do not run evenly in EPSG:3857, and in EPSG:5179 and 5186 north is not straight up.
 */
final class MapView {

    static final double WORLD_METERS = 2 * 20_037_508.342789244;
    private static final double MAX_MERCATOR_LATITUDE = 85.0511;
    private static final int STEPS_PER_SIDE = 16;
    /** A little under 8, so that the usual zoom levels get cells of 8 pixels and not of 16. */
    private static final double MIN_CELL_PIXELS = 7.5;

    /** Where the formulas for the Korean grids hold, with plenty of room around Korea: 115-140 E, 20-50 N. */
    private static final double[] KOREAN_GRIDS = {115, 20, 140, 50};

    /** The part of the world to read, and how many metres of EPSG:3857 one pixel covers there. */
    record Visible(FeatureFilter.Box box, double mercatorMetersPerPixel) {

        /** The finest PointDensity grid whose cells are at least 7.5 pixels wide, so 7.5 to 15. */
        PointDensity.Grid densityGrid() {
            double zoom = Math.log(WORLD_METERS / (mercatorMetersPerPixel * MIN_CELL_PIXELS * PointDensity.Grid.CELLS_PER_TILE))
                    / Math.log(2);
            return new PointDensity.Grid((int) Math.clamp(Math.floor(zoom), 0, PointDensity.Grid.MAX_ZOOM));
        }

        double densityCellPixels() {
            return WORLD_METERS / densityGrid().size() / mercatorMetersPerPixel;
        }
    }

    private final CoordinateTransformService transform;
    private final int width;
    private final int height;
    private final String crs;
    private final double minX;
    private final double minY;
    private final double maxX;
    private final double maxY;

    private MapView(CoordinateTransformService transform, int width, int height, String crs,
                    double x1, double y1, double x2, double y2) {
        this.transform = transform;
        this.width = width;
        this.height = height;
        this.crs = crs;
        this.minX = Math.min(x1, x2);
        this.minY = Math.min(y1, y2);
        this.maxX = Math.max(x1, x2);
        this.maxY = Math.max(y1, y2);
    }

    /** @param bbox minX,minY,maxX,maxY. For EPSG:4326 that is longitude first, also in WMS 1.3.0 requests. */
    static MapView of(CoordinateTransformService transform, int width, int height, String crs, String bbox) {
        String[] parts = bbox.split(",");
        if (parts.length != 4) {
            throw new IllegalArgumentException("Invalid BBOX: " + bbox);
        }
        double[] at = new double[4];
        for (int i = 0; i < 4; i++) {
            at[i] = Double.parseDouble(parts[i].trim());
            if (!Double.isFinite(at[i])) {
                throw new IllegalArgumentException("Coordinates must be finite numbers");
            }
        }
        MapView view = new MapView(transform, width, height, transform.normalizeCrs(crs), at[0], at[1], at[2], at[3]);
        if (!(view.unitsPerPixelX() > 0 && view.unitsPerPixelY() > 0) || Double.isInfinite(view.maxX - view.minX)
                || Double.isInfinite(view.maxY - view.minY)) {
            throw new IllegalArgumentException("BBOX needs a width and a height");
        }
        return view;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    /** Two requests with the same text here show the same picture. */
    String key() {
        return width + "x" + height + "|" + crs + "|" + minX + "," + minY + "," + maxX + "," + maxY;
    }

    /** Pixels from the top left corner. May lie outside the picture. */
    double[] toPixel(double lon, double lat) {
        CoordinateTransformService.Point2D at = transform.transform(lon, lat, "EPSG:4326", crs);
        return new double[]{(at.x() - minX) / unitsPerPixelX(), (maxY - at.y()) / unitsPerPixelY()};
    }

    /** Longitude and latitude of a pixel; empty outside the picture or outside the area of the CRS. */
    Optional<double[]> toLonLat(double pixelX, double pixelY) {
        double x = minX + pixelX * unitsPerPixelX();
        double y = maxY - pixelY * unitsPerPixelY();
        double[] area = areaOfCrs();
        if (pixelX < 0 || pixelY < 0 || pixelX > width || pixelY > height
                || x < area[0] || y < area[1] || x > area[2] || y > area[3]) {
            return Optional.empty();
        }
        CoordinateTransformService.Point2D at = transform.transform(x, y, crs, "EPSG:4326");
        return Optional.of(new double[]{at.x(), at.y()});
    }

    /** Length on the ground of some pixels to the right of or below a pixel, whichever is longer. */
    double groundMeters(double pixelX, double pixelY, int pixels) {
        double x = minX + pixelX * unitsPerPixelX();
        double y = maxY - pixelY * unitsPerPixelY();
        var here = transform.transform(x, y, crs, "EPSG:4326");
        var right = transform.transform(x + pixels * unitsPerPixelX(), y, crs, "EPSG:4326");
        var below = transform.transform(x, y - pixels * unitsPerPixelY(), crs, "EPSG:4326");
        return Math.max(transform.haversineMeters(here.x(), here.y(), right.x(), right.y()),
                transform.haversineMeters(here.x(), here.y(), below.x(), below.y()));
    }

    /**
     * The longitudes and latitudes to read for this picture and `marginPixels` around it, so that a symbol whose
     * middle is just outside is not cut off. Empty if the picture shows nothing of the area of its CRS.
     */
    Optional<Visible> visible(int marginPixels) {
        double[] area = areaOfCrs();
        double x1 = Math.max(minX - marginPixels * unitsPerPixelX(), area[0]);
        double y1 = Math.max(minY - marginPixels * unitsPerPixelY(), area[1]);
        double x2 = Math.min(maxX + marginPixels * unitsPerPixelX(), area[2]);
        double y2 = Math.min(maxY + marginPixels * unitsPerPixelY(), area[3]);
        if (x1 >= x2 || y1 >= y2) {
            return Optional.empty();
        }
        double[] b = envelope(x1, y1, x2, y2, crs, "EPSG:4326");
        double south = Math.max(b[1], -MAX_MERCATOR_LATITUDE);
        double north = Math.min(b[3], MAX_MERCATOR_LATITUDE);
        if (south >= north) {
            return Optional.empty();
        }
        double[] mercator = envelope(b[0], south, b[2], north, "EPSG:4326", "EPSG:3857");
        double metersPerPixel = Math.max((mercator[2] - mercator[0]) / ((x2 - x1) / unitsPerPixelX()),
                (mercator[3] - mercator[1]) / ((y2 - y1) / unitsPerPixelY()));
        return Optional.of(new Visible(new FeatureFilter.Box(b[0], b[1], b[2], b[3]), metersPerPixel));
    }

    private double unitsPerPixelX() {
        return (maxX - minX) / width;
    }

    private double unitsPerPixelY() {
        return (maxY - minY) / height;
    }

    private double[] areaOfCrs() {
        return switch (crs) {
            case "EPSG:4326" -> new double[]{-180, -90, 180, 90};
            case "EPSG:3857" -> new double[]{-WORLD_METERS / 2, -WORLD_METERS / 2, WORLD_METERS / 2, WORLD_METERS / 2};
            default -> envelope(KOREAN_GRIDS[0], KOREAN_GRIDS[1], KOREAN_GRIDS[2], KOREAN_GRIDS[3], "EPSG:4326", crs);
        };
    }

    /** The straight sides of a rectangle become curves in another CRS, so several points on each side are looked at. */
    private double[] envelope(double x1, double y1, double x2, double y2, String from, String to) {
        double[] box = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        for (int i = 0; i <= STEPS_PER_SIDE; i++) {
            double x = i == STEPS_PER_SIDE ? x2 : x1 + (x2 - x1) * i / STEPS_PER_SIDE;
            double y = i == STEPS_PER_SIDE ? y2 : y1 + (y2 - y1) * i / STEPS_PER_SIDE;
            for (double[] side : new double[][]{{x, y1}, {x, y2}, {x1, y}, {x2, y}}) {
                var p = transform.transform(side[0], side[1], from, to);
                box[0] = Math.min(box[0], p.x());
                box[1] = Math.min(box[1], p.y());
                box[2] = Math.max(box[2], p.x());
                box[3] = Math.max(box[3], p.y());
            }
        }
        return box;
    }
}
