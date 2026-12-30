package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.gis.CoordinateTransformService;
import io.github.duduri97.spatial.gis.CoordinateTransformService.LocalPlane;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateArrays;
import org.locationtech.jts.geom.CoordinateFilter;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryComponentFilter;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.util.GeometryTransformer;
import org.locationtech.jts.noding.SegmentString;
import org.locationtech.jts.noding.SegmentStringUtil;
import org.locationtech.jts.operation.buffer.BufferCurveSetBuilder;
import org.locationtech.jts.operation.buffer.BufferOp;
import org.locationtech.jts.operation.buffer.BufferParameters;
import org.locationtech.jts.operation.distance.IndexedFacetDistance;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.relateng.RelateNG;
import org.locationtech.jts.operation.relateng.RelatePredicate;
import org.locationtech.jts.operation.union.CascadedPolygonUnion;
import org.locationtech.jts.operation.union.UnionStrategy;
import org.locationtech.jts.operation.valid.IsValidOp;
import org.locationtech.jts.precision.GeometryPrecisionReducer;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Measures shapes given in longitude and latitude, without a database.
 * <p>
 * An edge is a straight line in longitude and latitude, as GeoJSON defines it. What is inside and what overlaps is
 * decided right there. Metres come from a flat plane around the middle of the shape, where a long edge is a slight
 * curve and therefore gets a point every kilometre.
 */
@Component
public class ShapeCalculator {

    /** Eight decimals of a degree, about a millimetre. Results are put on this grid and are valid on it. */
    static final PrecisionModel GRID = new PrecisionModel(100_000_000);

    private static final double MAX_EXTENT_METERS = 100_000;
    private static final double METERS_PER_DEGREE = 111_320;
    private static final double MAX_EDGE_METERS = 1_000;
    private static final int MAX_PLANE_POINTS = 50_000;
    private static final int MAX_RESULT_POINTS = 200_000;
    /** JTS compares every ring of a buffer with all the others: rings times corners. */
    private static final long MAX_RING_WORK = 20_000_000;
    /** Up to here all parts at once are faster, above it one after the other. */
    private static final long MAX_WORK_AT_ONCE = 5_000_000;
    private static final int EDGES_AT_ONCE = 8;
    /** For the two steps that go part by part, and so can be stopped. */
    private static final long MAX_NANOS = 2_000_000_000;
    /** 16 straight pieces per quarter circle: the area of a circle comes out 0.16% too small. */
    private static final BufferParameters ROUND = new BufferParameters(16);

    /** @param lengthMeters a line's length, or the length of all rings of a polygon, holes included */
    public record Measured(double areaSqm, double lengthMeters, Coordinate centroid, Coordinate pointInside) {
    }

    /** @param intersection empty if the shapes are apart; a point or line if they only touch */
    public record Overlaid(boolean intersects, double distanceMeters, Geometry intersection) {
    }

    private final CoordinateTransformService transform;

    public ShapeCalculator(CoordinateTransformService transform) {
        this.transform = transform;
    }

    public Measured measure(Geometry shape) {
        checkExtent(shape.getEnvelopeInternal(), 0);
        return measure(shape, MAX_PLANE_POINTS);
    }

    /** The shape and everything up to `meters` around it. */
    public Geometry buffer(Geometry shape, double meters) {
        checkExtent(shape.getEnvelopeInternal(), meters);
        LocalPlane plane = planeAround(shape.getEnvelopeInternal());
        List<Geometry> parts = parts(toMeters(shape, plane, MAX_PLANE_POINTS));
        List<SegmentString> outlines = new ArrayList<>();
        for (Geometry part : parts) {
            @SuppressWarnings("unchecked")
            List<SegmentString> rings = new BufferCurveSetBuilder(part, meters, part.getPrecisionModel(), ROUND).getCurves();
            outlines.addAll(rings);
            long corners = rings.stream().mapToLong(SegmentString::size).sum();
            if (rings.size() > 1 && rings.size() * corners > MAX_RING_WORK) {
                throw new IllegalArgumentException("The shape is too complex here: too many holes for a buffer");
            }
        }
        long allCorners = outlines.stream().mapToLong(SegmentString::size).sum();
        if (allCorners > MAX_RESULT_POINTS) {
            throw new IllegalArgumentException("The shape is too complex here: its buffer has too many corners");
        }
        CrossingLimit.check(outlines);
        PointByPoint toLonLat = new PointByPoint(plane::toLonLat, MAX_EDGE_METERS, MAX_RESULT_POINTS);
        List<Geometry> buffers = new ArrayList<>();
        long start = System.nanoTime();
        if (outlines.size() * allCorners <= MAX_WORK_AT_ONCE) {
            parts = List.of(shape.getFactory().buildGeometry(parts));
        }
        for (Geometry part : parts) {
            checkTime(start);
            buffers.add(toLonLat.transform(new BufferOp(part, ROUND).getResultGeometry(meters)));
        }
        Geometry wider = eachOnGrid(buffers.size() == 1 ? buffers.getFirst() : union(buffers, null, start), start);
        Envelope there = wider.getEnvelopeInternal();
        if (there.getMinX() < -180 || there.getMaxX() > 180
                || Math.max(-there.getMinY(), there.getMaxY()) > GeoJsonShapes.MAX_LATITUDE) {
            throw new IllegalArgumentException("The buffer would cross the 180th meridian or latitude 85");
        }
        return wider;
    }

    public Overlaid overlay(Geometry a, Geometry b) {
        Envelope both = new Envelope(a.getEnvelopeInternal());
        both.expandToInclude(b.getEnvelopeInternal());
        checkExtent(both, 0);
        CrossingLimit.check(lines(a, b));
        // The overlay puts everything on the grid first, and lines closer than a cell then meet at every corner.
        CrossingLimit.checkOnGrid(lines(onGrid(a), onGrid(b)), GRID.gridSize());
        if (RelateNG.relate(a, b, RelatePredicate.intersects())) {
            Geometry common = OverlayNG.overlay(a, b, OverlayNG.INTERSECTION, GRID);
            // A point on a slanted edge may be next to that edge after both are put on the grid.
            return new Overlaid(true, 0, common.isEmpty() ? OverlayNG.overlay(a, b, OverlayNG.INTERSECTION) : common);
        }
        LocalPlane plane = planeAround(both);
        double meters = distance(toMeters(a, plane, MAX_PLANE_POINTS), toMeters(b, plane, MAX_PLANE_POINTS));
        return new Overlaid(false, meters, a.getFactory().createEmpty(-1));
    }

    /** For shapes made here: a buffer may come out a few metres wider than what is accepted from outside. */
    Measured measureResult(Geometry shape) {
        return measure(shape, 2 * MAX_RESULT_POINTS);
    }

    private Measured measure(Geometry shape, int maxPoints) {
        LocalPlane plane = planeAround(shape.getEnvelopeInternal());
        Geometry flat = toMeters(shape, plane, maxPoints);
        Coordinate middle = flat.getCentroid().getCoordinate();
        double[] centroid = plane.toLonLat(middle.x, middle.y);
        return new Measured(flat.getArea(), flat.getLength(),
                new Coordinate(centroid[0], centroid[1]), shape.getInteriorPoint().getCoordinate());
    }

    private static void checkExtent(Envelope box, double marginMeters) {
        double nearestToEquator = box.getMinY() <= 0 && box.getMaxY() >= 0 ? 0
                : Math.min(Math.abs(box.getMinY()), Math.abs(box.getMaxY()));
        double width = box.getWidth() * METERS_PER_DEGREE * Math.cos(Math.toRadians(nearestToEquator)) + 2 * marginMeters;
        double height = box.getHeight() * METERS_PER_DEGREE + 2 * marginMeters;
        if (width > MAX_EXTENT_METERS || height > MAX_EXTENT_METERS) {
            throw new IllegalArgumentException("The area is too large: at most 100 km wide and 100 km high, buffer included");
        }
    }

    private LocalPlane planeAround(Envelope box) {
        return transform.planeAt((box.getMinX() + box.getMaxX()) / 2, (box.getMinY() + box.getMaxY()) / 2);
    }

    private static List<SegmentString> lines(Geometry a, Geometry b) {
        List<SegmentString> lines = new ArrayList<>();
        for (Geometry shape : List.of(a, b)) {
            for (Object line : SegmentStringUtil.extractBasicSegmentStrings(shape)) {
                lines.add((SegmentString) line);
            }
        }
        return lines;
    }

    private static Geometry onGrid(Geometry shape) {
        Geometry copy = shape.copy();
        copy.apply((CoordinateFilter) GRID::makePrecise);
        copy.geometryChanged();
        return copy;
    }

    /**
     * For two shapes that are apart. IndexedFacetDistance on both at once queues pairs of edges, and for shapes that are
     * everywhere equally far apart that is all pairs: a gigabyte. A few edges at a time need next to nothing.
     */
    private static double distance(Geometry a, Geometry b) {
        long start = System.nanoTime();
        boolean aIsLarger = a.getNumPoints() > b.getNumPoints();
        IndexedFacetDistance larger = new IndexedFacetDistance(aIsLarger ? a : b);
        double[] nearest = {Double.POSITIVE_INFINITY};
        (aIsLarger ? b : a).apply((GeometryComponentFilter) part -> {
            if (!(part instanceof LineString || part instanceof Point)) {
                return;
            }
            Coordinate[] all = part.getCoordinates();
            for (int i = 0; i == 0 || i < all.length - 1; i += EDGES_AT_ONCE) {
                checkTime(start);
                Geometry some = all.length == 1 ? part
                        : part.getFactory().createLineString(Arrays.copyOfRange(all, i, Math.min(all.length, i + EDGES_AT_ONCE + 1)));
                nearest[0] = Math.min(nearest[0], larger.distance(some));
            }
        });
        return nearest[0];
    }

    /** Polygon by polygon. All at once, JTS needs 19 seconds for 1,500 circles in a row: its index of corners becomes a list. */
    private static Geometry eachOnGrid(Geometry polygons, long start) {
        List<Geometry> reduced = new ArrayList<>();
        for (int i = 0; i < polygons.getNumGeometries(); i++) {
            Geometry one = GeometryPrecisionReducer.reduce(polygons.getGeometryN(i), GRID);
            // Nothing is left of a sliver thinner than a grid cell.
            for (int k = 0; !one.isEmpty() && k < one.getNumGeometries(); k++) {
                reduced.add(one.getGeometryN(k));
            }
        }
        Geometry all = polygons.getFactory().buildGeometry(reduced);
        // Two polygons with less than a grid cell between them may touch now.
        return IsValidOp.isValid(all) ? all : union(reduced, GRID, start);
    }

    /**
     * Two by two, so it can be stopped in between.
     * @param grid null to keep corners where they are
     */
    private static Geometry union(List<Geometry> polygons, PrecisionModel grid, long start) {
        return CascadedPolygonUnion.union(polygons, new UnionStrategy() {
            @Override
            public Geometry union(Geometry a, Geometry b) {
                checkTime(start);
                return grid == null ? OverlayNGRobust.overlay(a, b, OverlayNG.UNION) : OverlayNG.overlay(a, b, OverlayNG.UNION, grid);
            }

            @Override
            public boolean isFloatingPrecision() {
                return grid == null;
            }
        });
    }

    private static void checkTime(long start) {
        if (System.nanoTime() - start > MAX_NANOS) {
            throw new IllegalArgumentException("The shape is too complex here: the calculation takes too long");
        }
    }

    /**
     * The points, lines or polygons of a shape. JTS 1.20 buffers a line that ends where it began as if it were a ring,
     * and with a distance larger than the line parts of the result go missing. So its first edge becomes a part of its
     * own: what is left cannot be closed.
     */
    private static List<Geometry> parts(Geometry flat) {
        List<Geometry> parts = new ArrayList<>();
        for (int i = 0; i < flat.getNumGeometries(); i++) {
            Geometry part = flat.getGeometryN(i);
            if (part instanceof LineString line && line.isClosed()) {
                Coordinate[] all = CoordinateArrays.removeRepeatedPoints(line.getCoordinates());
                if (all.length < 2) {
                    // Different positions in degrees, the same one in metres.
                    parts.add(line.getStartPoint());
                    continue;
                }
                parts.add(flat.getFactory().createLineString(Arrays.copyOfRange(all, 0, 2)));
                parts.add(flat.getFactory().createLineString(Arrays.copyOfRange(all, 1, all.length)));
            } else {
                parts.add(part);
            }
        }
        return parts;
    }

    private static Geometry toMeters(Geometry shape, LocalPlane plane, int maxPoints) {
        return new PointByPoint(plane::toMeters, MAX_EDGE_METERS / METERS_PER_DEGREE, maxPoints).transform(shape);
    }

    private interface Projection {
        double[] apply(double x, double y);
    }

    /** Moves every position, after splitting edges longer than `longest` (in the units of the shape). */
    private static final class PointByPoint extends GeometryTransformer {

        private final Projection projection;
        private final double longest;
        private final int maxPoints;
        private int points;

        PointByPoint(Projection projection, double longest, int maxPoints) {
            this.maxPoints = maxPoints;
            this.projection = projection;
            this.longest = longest;
        }

        @Override
        protected CoordinateSequence transformCoordinates(CoordinateSequence line, Geometry parent) {
            List<Coordinate> moved = new ArrayList<>(line.size());
            for (int i = 0; i < line.size(); i++) {
                Coordinate to = line.getCoordinate(i);
                Coordinate from = i == 0 ? to : line.getCoordinate(i - 1);
                int pieces = Math.max(1, (int) Math.ceil(from.distance(to) / longest));
                points += pieces;
                if (points > maxPoints) {
                    throw new IllegalArgumentException("The shape is too complex here: too many corners or long edges");
                }
                for (int k = 1; k <= pieces; k++) {
                    double part = (double) k / pieces;
                    // The last piece ends exactly on the given position, so rings stay closed.
                    double[] there = k == pieces ? projection.apply(to.x, to.y)
                            : projection.apply(from.x + (to.x - from.x) * part, from.y + (to.y - from.y) * part);
                    moved.add(new Coordinate(there[0], there[1]));
                }
            }
            return factory.getCoordinateSequenceFactory().create(moved.toArray(Coordinate[]::new));
        }
    }
}
