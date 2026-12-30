package io.github.duduri97.spatial.gis;

import java.util.List;

/** Finds the features closest to a point, nearest first. */
public interface NearbySearch {

    record Found(FeatureRow feature, double meters) {
    }

    /** @param layer null for every layer */
    List<Found> nearest(double lon, double lat, double radiusMeters, String layer, int limit);
}
