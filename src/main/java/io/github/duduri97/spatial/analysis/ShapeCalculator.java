package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.gis.CoordinateTransformService;
import io.github.duduri97.spatial.gis.CoordinateTransformService.LocalPlane;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateSequence;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.geom.util.GeometryTransformer;
import org.locationtech.jts.noding.SegmentString;
import org.locationtech.jts.noding.SegmentStringUtil;
import org.locationtech.jts.operation.buffer.BufferCurveSetBuilder;
import org.locationtech.jts.operation.buffer.BufferOp;
import org.locationtech.jts.operation.buffer.BufferParameters;
import org.locationtech.jts.operation.distance.IndexedFacetDistance;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.relateng.RelateNG;
import org.locationtech.jts.operation.relateng.RelatePredicate;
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
    /** The time for a buffer grows with the square of this: 500 separate points take about a second. */
    private static final int MAX_BUFFER_PARTS = 500;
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
        Geometry flat = cutLoops(toMeters(shape, plane, MAX_PLANE_POINTS));
        @SuppressWarnings("unchecked")
        List<SegmentString> outline = new BufferCurveSetBuilder(flat, meters, flat.getPrecisionModel(), ROUND).getCurves();
        if (outline.size() > MAX_BUFFER_PARTS) {
            throw new IllegalArgumentException("A buffer takes at most " + MAX_BUFFER_PARTS + " separate parts and holes");
        }
        if (outline.stream().mapToLong(SegmentString::size).sum() > MAX_RESULT_POINTS) {
            throw new IllegalArgumentException("The shape is too complex here: its buffer has too many corners");
        }
        CrossingLimit.check(outline);
        Geometry wider = toLonLat(new BufferOp(flat, ROUND).getResultGeometry(meters), plane);
        Envelope there = wider.getEnvelopeInternal();
        if (there.getMinX() < -180 || there.getMaxX() > 180
                || Math.max(-there.getMinY(), there.getMaxY()) > GeoJsonShapes.MAX_LATITUDE) {
            throw new IllegalArgumentException("The buffer would cross the 180th meridian or latitude 85");
        }
        return GeometryPrecisionReducer.reduce(wider, GRID);
    }

    public Overlaid overlay(Geometry a, Geometry b) {
        Envelope both = new Envelope(a.getEnvelopeInternal());
        both.expandToInclude(b.getEnvelopeInternal());
        checkExtent(both, 0);
        CrossingLimit.check(lines(a, b));
        if (RelateNG.relate(a, b, RelatePredicate.intersects())) {
            Geometry common = OverlayNG.overlay(a, b, OverlayNG.INTERSECTION, GRID);
            // A point on a slanted edge may be next to that edge after both are put on the grid.
            return new Overlaid(true, 0, common.isEmpty() ? OverlayNG.overlay(a, b, OverlayNG.INTERSECTION) : common);
        }
        LocalPlane plane = planeAround(both);
        double meters = IndexedFacetDistance.distance(toMeters(a, plane, MAX_PLANE_POINTS), toMeters(b, plane, MAX_PLANE_POINTS));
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

    /**
     * JTS 1.20 buffers a line that ends where it began as if it were a ring, and with a distance larger than the line
     * parts of the result go missing. In two halves it is an ordinary line, and the result is the same shape.
     */
    private static Geometry cutLoops(Geometry flat) {
        if (flat.getDimension() != 1) {
            return flat;
        }
        List<LineString> open = new ArrayList<>();
        for (int i = 0; i < flat.getNumGeometries(); i++) {
            LineString line = (LineString) flat.getGeometryN(i);
            if (line.isClosed()) {
                Coordinate[] all = line.getCoordinates();
                int half = all.length / 2;
                open.add(flat.getFactory().createLineString(Arrays.copyOfRange(all, 0, half + 1)));
                open.add(flat.getFactory().createLineString(Arrays.copyOfRange(all, half, all.length)));
            } else {
                open.add(line);
            }
        }
        return flat.getFactory().createMultiLineString(open.toArray(LineString[]::new));
    }

    private static Geometry toMeters(Geometry shape, LocalPlane plane, int maxPoints) {
        return new PointByPoint(plane::toMeters, MAX_EDGE_METERS / METERS_PER_DEGREE, maxPoints).transform(shape);
    }

    private static Geometry toLonLat(Geometry flat, LocalPlane plane) {
        return new PointByPoint(plane::toLonLat, MAX_EDGE_METERS, MAX_RESULT_POINTS).transform(flat);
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
