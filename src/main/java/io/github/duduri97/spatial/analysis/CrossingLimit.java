package io.github.duduri97.spatial.analysis;

import org.locationtech.jts.algorithm.Distance;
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

    /** Lines closer than this count as crossing. */
    private final double near;

    private CrossingLimit(double near) {
        this.near = near;
    }

    static void check(List<SegmentString> lines) {
        check(lines, 0);
    }

    /**
     * For what is calculated on a grid: a line is bent to every corner whose cell it passes through, without crossing
     * anything. The farthest point of a cell is 0.71 cells away from its middle.
     */
    static void checkOnGrid(List<SegmentString> lines, double cell) {
        check(lines, 0.75 * cell);
    }

    private static void check(List<SegmentString> lines, double near) {
        CrossingLimit limit = new CrossingLimit(near);
        new MCIndexNoder(limit, near).computeNodes(lines);
        if (limit.isDone()) {
            throw new IllegalArgumentException("The shape is too complex here: its lines cross or lie close together too often");
        }
    }

    @Override
    public void processIntersections(SegmentString a, int i, SegmentString b, int j) {
        pairs++;
        intersector.computeIntersection(a.getCoordinate(i), a.getCoordinate(i + 1), b.getCoordinate(j), b.getCoordinate(j + 1));
        if (intersector.hasIntersection() || near > 0 && near > Distance.segmentToSegment(
                a.getCoordinate(i), a.getCoordinate(i + 1), b.getCoordinate(j), b.getCoordinate(j + 1))) {
            crossings++;
        }
    }

    @Override
    public boolean isDone() {
        return crossings > MAX_CROSSINGS || pairs > MAX_PAIRS;
    }
}
