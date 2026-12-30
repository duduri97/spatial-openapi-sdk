package io.github.duduri97.spatial.gis;

import java.util.Locale;

/** Which features to read. A null layer means every layer, a null box means everywhere. */
public record FeatureFilter(String layer, Box box) {

    public record Box(double minLon, double minLat, double maxLon, double maxLat) {

        boolean coversTheWorld() {
            return minLon <= -180 && minLat <= -90 && maxLon >= 180 && maxLat >= 90;
        }
    }

    /** A box around the whole world is dropped: the database should not compare a million rows with it. */
    public FeatureFilter {
        if (layer != null && layer.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid layer");
        }
        layer = layer == null || layer.isBlank() || "ALL".equalsIgnoreCase(layer.trim())
                ? null : layer.trim().toUpperCase(Locale.ROOT);
        box = box == null || box.coversTheWorld() ? null : box;
    }
}
