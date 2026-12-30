package io.github.duduri97.spatial.analysis;

import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryCollection;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.PrecisionModel;
import org.locationtech.jts.operation.valid.IsValidOp;
import org.locationtech.jts.operation.valid.TopologyValidationError;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * GeoJSON geometry (RFC 7946, longitude and latitude) to JTS and back.
 * A broken shape is refused and never repaired: a repaired one would be a different shape than the caller sent.
 */
final class GeoJsonShapes {

    static final int MAX_VERTICES = 10_000;
    /** Beyond this the transverse Mercator and web map projections stop being useful. */
    static final double MAX_LATITUDE = 85.0;
    private static final GeometryFactory SHAPES = new GeometryFactory(new PrecisionModel(), 4326);

    private final String name;
    private int vertices;

    private GeoJsonShapes(String name) {
        this.name = name;
    }

    /** @param name what the caller calls this shape, for messages */
    static Geometry read(JsonNode node, String name) {
        return new GeoJsonShapes(name).read(node);
    }

    private Geometry read(JsonNode node) {
        if (node != null && "Feature".equals(text(node.get("type")))) {
            node = node.get("geometry");
        }
        if (node == null || !node.isObject()) {
            throw invalid("must be a GeoJSON geometry");
        }
        JsonNode coordinates = node.get("coordinates");
        Geometry shape = switch (text(node.get("type"))) {
            case "Point" -> SHAPES.createPoint(position(coordinates));
            case "LineString" -> line(coordinates);
            case "Polygon" -> polygon(coordinates);
            case "MultiPoint" -> SHAPES.createMultiPoint(parts(coordinates, c -> SHAPES.createPoint(position(c))).toArray(Point[]::new));
            case "MultiLineString" -> SHAPES.createMultiLineString(parts(coordinates, this::line).toArray(LineString[]::new));
            case "MultiPolygon" -> SHAPES.createMultiPolygon(parts(coordinates, this::polygon).toArray(Polygon[]::new));
            default -> throw invalid("has an unsupported type (use Point, LineString, Polygon or their Multi forms)");
        };
        TopologyValidationError error = new IsValidOp(shape).getValidationError();
        if (error != null) {
            Coordinate at = error.getCoordinate();
            throw invalid("is not valid: " + error.getMessage()
                    + (at == null ? "" : String.format(Locale.ROOT, " at %.6f, %.6f", at.x, at.y)));
        }
        return shape;
    }

    private Polygon polygon(JsonNode rings) {
        List<LinearRing> all = parts(rings, this::ring);
        return SHAPES.createPolygon(all.getFirst(), all.subList(1, all.size()).toArray(LinearRing[]::new));
    }

    private LinearRing ring(JsonNode positions) {
        Coordinate[] ring = positions(positions, 4);
        if (!ring[0].equals2D(ring[ring.length - 1])) {
            throw invalid("has a ring that is not closed: the last position must repeat the first");
        }
        return SHAPES.createLinearRing(ring);
    }

    private LineString line(JsonNode positions) {
        return SHAPES.createLineString(positions(positions, 2));
    }

    private Coordinate[] positions(JsonNode positions, int least) {
        Coordinate[] all = parts(positions, this::position).toArray(Coordinate[]::new);
        if (all.length < least) {
            throw invalid("needs at least " + least + " positions in each line or ring");
        }
        return all;
    }

    /** A third number (elevation) is allowed and left out: everything here is measured on the ground. */
    private Coordinate position(JsonNode position) {
        if (++vertices > MAX_VERTICES) {
            throw invalid("has more than " + MAX_VERTICES + " positions");
        }
        if (position == null || !position.isArray() || position.size() < 2
                || !position.get(0).isNumber() || !position.get(1).isNumber()) {
            throw invalid("needs positions of the form [longitude, latitude]");
        }
        double lon = number(position.get(0));
        double lat = number(position.get(1));
        if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= MAX_LATITUDE)) {
            throw invalid("has a position out of range: longitude is -180 to 180, latitude -85 to 85");
        }
        return new Coordinate(lon, lat);
    }

    private <T> List<T> parts(JsonNode array, Function<JsonNode, T> read) {
        if (array == null || !array.isArray() || array.isEmpty()) {
            throw invalid("has missing or empty coordinates");
        }
        List<T> parts = new ArrayList<>(Math.min(array.size(), MAX_VERTICES));
        array.forEach(part -> parts.add(read.apply(part)));
        return parts;
    }

    private IllegalArgumentException invalid(String problem) {
        return new IllegalArgumentException(name + " " + problem);
    }

    /** Infinity for what does not fit, like an integer of 400 digits: Jackson would throw. */
    static double number(JsonNode number) {
        return number.isNumber() ? number.asDouble(Double.POSITIVE_INFINITY) : Double.NaN;
    }

    private static String text(JsonNode node) {
        return node != null && node.isString() ? node.asString() : "";
    }

    static Map<String, Object> write(Geometry shape) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("type", shape.getGeometryType());
        if (shape instanceof GeometryCollection && "GeometryCollection".equals(shape.getGeometryType())) {
            json.put("geometries", parts(shape, GeoJsonShapes::write));
        } else {
            json.put("coordinates", coordinates(shape));
        }
        return json;
    }

    private static Object coordinates(Geometry shape) {
        return switch (shape) {
            case Point point -> position(point.getCoordinate());
            case LineString line -> positions(line.getCoordinates());
            case Polygon polygon -> {
                List<Object> rings = new ArrayList<>();
                rings.add(ring(polygon.getExteriorRing(), true));
                for (int i = 0; i < polygon.getNumInteriorRing(); i++) {
                    rings.add(ring(polygon.getInteriorRingN(i), false));
                }
                yield rings;
            }
            default -> parts(shape, GeoJsonShapes::coordinates);
        };
    }

    private static <T> List<T> parts(Geometry shape, Function<Geometry, T> write) {
        return IntStream.range(0, shape.getNumGeometries()).mapToObj(i -> write.apply(shape.getGeometryN(i))).toList();
    }

    /** RFC 7946: outer rings run counterclockwise, holes clockwise. */
    private static List<List<Double>> ring(LinearRing ring, boolean counterclockwise) {
        boolean asIs = Orientation.isCCW(ring.getCoordinateSequence()) == counterclockwise;
        return positions((asIs ? ring : ring.reverse()).getCoordinates());
    }

    private static List<List<Double>> positions(Coordinate[] line) {
        List<List<Double>> positions = new ArrayList<>(line.length);
        for (Coordinate c : line) {
            positions.add(position(c));
        }
        return positions;
    }

    static List<Double> position(Coordinate c) {
        return List.of(ShapeCalculator.GRID.makePrecise(c.x), ShapeCalculator.GRID.makePrecise(c.y));
    }
}
