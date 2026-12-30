package io.github.duduri97.spatial.analysis;

import io.github.duduri97.spatial.analysis.ShapeCalculator.Measured;
import io.github.duduri97.spatial.analysis.ShapeCalculator.Overlaid;
import io.github.duduri97.spatial.gis.FeatureFilter;
import io.github.duduri97.spatial.gis.FeatureRow;
import io.github.duduri97.spatial.gis.FeaturesWithin;
import jakarta.servlet.http.HttpServletRequest;
import org.locationtech.jts.geom.Geometry;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** Analysis of real shapes. Every shape is a GeoJSON geometry (or a Feature) in longitude and latitude. */
@RestController
@RequestMapping(path = "/openapi/v1/analysis", consumes = MediaType.APPLICATION_JSON_VALUE)
public class ShapeAnalysisController {

    private static final int MAX_BODY_BYTES = 1_048_576;
    private static final double MIN_BUFFER_METERS = 0.1;
    private static final double MAX_BUFFER_METERS = 50_000;
    private static final int DEFAULT_FEATURES = 100;
    private static final int MAX_FEATURES = 1_000;

    private final ShapeCalculator calculator;
    private final FeaturesWithin featuresWithin;
    private final AnalysisGate gate;
    private final ObjectMapper mapper;

    public ShapeAnalysisController(ShapeCalculator calculator, FeaturesWithin featuresWithin, AnalysisGate gate, ObjectMapper mapper) {
        this.calculator = calculator;
        this.featuresWithin = featuresWithin;
        this.gate = gate;
        this.mapper = mapper;
    }

    @PostMapping("/measure")
    public Map<String, Object> measure(HttpServletRequest request) throws IOException {
        return answer(request, body -> {
            Geometry shape = GeoJsonShapes.read(body.get("geometry"), "geometry");
            Measured measured = calculator.measure(shape);
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("type", shape.getGeometryType());
            answer.put("areaSqm", round(measured.areaSqm()));
            answer.put("lengthMeters", round(measured.lengthMeters()));
            answer.put("centroid", GeoJsonShapes.position(measured.centroid()));
            answer.put("pointInside", GeoJsonShapes.position(measured.pointInside()));
            return answer;
        });
    }

    @PostMapping("/buffer")
    public Map<String, Object> buffer(HttpServletRequest request) throws IOException {
        return answer(request, body -> {
            double meters = number(body, "distanceMeters", null, MIN_BUFFER_METERS, MAX_BUFFER_METERS);
            Geometry wider = calculator.buffer(GeoJsonShapes.read(body.get("geometry"), "geometry"), meters);
            Measured measured = calculator.measureResult(wider);
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("distanceMeters", meters);
            answer.put("areaSqm", round(measured.areaSqm()));
            answer.put("lengthMeters", round(measured.lengthMeters()));
            answer.put("geometry", GeoJsonShapes.write(wider));
            return answer;
        });
    }

    @PostMapping("/overlay")
    public Map<String, Object> overlay(HttpServletRequest request) throws IOException {
        return answer(request, body -> {
            Overlaid overlaid = calculator.overlay(GeoJsonShapes.read(body.get("a"), "a"), GeoJsonShapes.read(body.get("b"), "b"));
            Geometry common = overlaid.intersection();
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("intersects", overlaid.intersects());
            answer.put("distanceMeters", round(overlaid.distanceMeters()));
            answer.put("overlapAreaSqm", common.isEmpty() ? 0.0 : round(calculator.measureResult(common).areaSqm()));
            answer.put("intersection", common.isEmpty() ? null : GeoJsonShapes.write(common));
            return answer;
        });
    }

    @PostMapping("/features-within")
    public Map<String, Object> featuresWithin(HttpServletRequest request) throws IOException {
        return answer(request, body -> {
            String layer = layer(body);
            double limit = number(body, "limit", (double) DEFAULT_FEATURES, 0, MAX_FEATURES);
            if (limit != Math.rint(limit)) {
                throw new IllegalArgumentException("limit must be a whole number");
            }
            Geometry area = GeoJsonShapes.read(body.get("geometry"), "geometry");
            if (area.getDimension() != 2) {
                throw new IllegalArgumentException("geometry must be a Polygon or MultiPolygon");
            }
            double areaSqm = calculator.measure(area).areaSqm();
            FeaturesWithin.Found found = featuresWithin.find(area, layer, (int) limit);
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("type", "FeatureCollection");
            answer.put("matched", found.count());
            answer.put("matchedByLayer", found.countByLayer());
            answer.put("areaSqm", round(areaSqm));
            answer.put("count", found.first().size());
            answer.put("truncated", found.count() > found.first().size());
            answer.put("features", found.first().stream().map(FeatureRow::toGeoJson).toList());
            return answer;
        });
    }

    /** Parsing is inside the gate too: a megabyte of JSON takes many times that in memory. */
    private Map<String, Object> answer(HttpServletRequest request, Function<JsonNode, Map<String, Object>> analysis) throws IOException {
        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("The request is larger than 1 MB");
        }
        return gate.run(() -> analysis.apply(parse(body)));
    }

    private JsonNode parse(byte[] bytes) {
        try {
            JsonNode body = mapper.readTree(bytes);
            if (body != null && body.isObject()) {
                return body;
            }
        } catch (JacksonException ex) {
            // Falls through: the parser's own message quotes the input, which does not belong in an answer.
        }
        throw new IllegalArgumentException("The request body must be a JSON object");
    }

    private static String layer(JsonNode body) {
        JsonNode layer = body.get("layer");
        if (layer != null && !layer.isNull() && !layer.isString()) {
            throw new IllegalArgumentException("layer must be a text");
        }
        return new FeatureFilter(layer == null || layer.isNull() ? null : layer.asString(), null).layer();
    }

    private static double number(JsonNode body, String name, Double otherwise, double least, double most) {
        JsonNode value = body.get(name);
        if ((value == null || value.isNull()) && otherwise != null) {
            return otherwise;
        }
        double number = value == null ? Double.NaN : GeoJsonShapes.number(value);
        if (!(number >= least && number <= most)) {
            throw new IllegalArgumentException(name + " must be a number from " + least + " to " + most);
        }
        return number;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
