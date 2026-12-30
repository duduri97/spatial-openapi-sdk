package io.github.duduri97.spatial.gis;

import org.locationtech.jts.geom.Geometry;

import java.util.List;
import java.util.SequencedMap;

/** Finds the features inside a polygon given in longitude and latitude. A feature on the edge is inside. */
public interface FeaturesWithin {

    /** @param countByLayer all of them, by layer name; @param first the lowest ids */
    record Found(SequencedMap<String, Long> countByLayer, List<FeatureRow> first) {

        public long count() {
            return countByLayer.values().stream().mapToLong(Long::longValue).sum();
        }
    }

    /** @param layer null for every layer; @param limit how many rows to return, 0 for the counts only */
    Found find(Geometry polygon, String layer, int limit);
}
