package io.github.duduri97.spatial.gis;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One row of spatial_features, read without JPA. */
public record FeatureRow(long id, String layerCode, String name, String category,
                         double longitude, double latitude, double elevation, String description) {

    static final String COLUMNS = "f.id, f.layer_code, f.name, f.category, f.longitude, f.latitude, f.elevation, f.description";

    static FeatureRow read(ResultSet rs, int rowNumber) throws SQLException {
        return new FeatureRow(rs.getLong("id"), rs.getString("layer_code"), rs.getString("name"), rs.getString("category"),
                rs.getDouble("longitude"), rs.getDouble("latitude"), rs.getDouble("elevation"), rs.getString("description"));
    }

    public Map<String, Object> toGeoJson() {
        return toGeoJson(longitude, latitude);
    }

    /** The caller may add more properties. x and y are the position in the CRS of the answer. */
    Map<String, Object> toGeoJson(double x, double y) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("id", id);
        properties.put("layerCode", layerCode);
        properties.put("name", name);
        properties.put("category", category);
        properties.put("elevation", elevation);
        properties.put("description", description);

        Map<String, Object> geometry = new LinkedHashMap<>();
        geometry.put("type", "Point");
        geometry.put("coordinates", List.of(x, y, elevation));

        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("type", "Feature");
        feature.put("id", id);
        feature.put("geometry", geometry);
        feature.put("properties", properties);
        return feature;
    }
}
