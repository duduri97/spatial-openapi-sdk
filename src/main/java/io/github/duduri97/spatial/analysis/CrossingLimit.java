package io.github.duduri97.spatial.analysis;

import org.locationtech.jts.algorithm.LineIntersector;
import org.locationtech.jts.algorithm.RobustLineIntersector;
import org.locationtech.jts.noding.MCIndexNoder;
import org.locationtech.jts.noding.SegmentIntersector;
import org.locationtech.jts.noding.SegmentString;

import java.util.List;

/**
 * Stops before a calculation that would not end. A few thousand lines can cross each other millions of times, and
 * every crossing becomes a node in memory: 10,000 positions were enough to fill 1.5 GB. Counting crossings needs
 * almost no memory and gives up at the limit.
 */
final class CrossingLimit implements SegmentIntersector {

    private static final int MAX_CROSSINGS = 50_000;
    private static final int MAX_PAIRS = 2_000_000;

    private final LineIntersector intersector = new RobustLineIntersector();
    private int crossings;
    private int pairs;

    private CrossingLimit() {
    }

    static void check(List<SegmentString> lines) {
        CrossingLimit limit = new CrossingLimit();
        new MCIndexNoder(limit).computeNodes(lines);
        if (limit.isDone()) {
            throw new IllegalArgumentException("The shape is too complex here: its lines cross or lie close together too often");
        }
    }

    @Override
    public void processIntersections(SegmentString a, int i, SegmentString b, int j) {
        pairs++;
        intersector.computeIntersection(a.getCoordinate(i), a.getCoordinate(i + 1), b.getCoordinate(j), b.getCoordinate(j + 1));
        if (intersector.hasIntersection()) {
            crossings++;
        }
    }

    @Override
    public boolean isDone() {
        return crossings > MAX_CROSSINGS || pairs > MAX_PAIRS;
    }
}
