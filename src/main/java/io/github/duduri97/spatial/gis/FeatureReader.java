package io.github.duduri97.spatial.gis;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads spatial_features a limited number of rows at a time, always in id order.
 * Every call takes a connection and gives it back, so nothing here holds one while an answer is being sent.
 */
@Repository
public class FeatureReader {

    /** `more` tells that there were rows after the last one. */
    public record Slice(List<FeatureRow> rows, boolean more) {

        static Slice of(List<FeatureRow> oneExtra, int limit) {
            boolean more = oneExtra.size() > limit;
            return new Slice(more ? List.copyOf(oneExtra.subList(0, limit)) : oneExtra, more);
        }

        long lastId() {
            return rows.getLast().id();
        }
    }

    /** How many rows match now, and the highest id among them (0 if there are none). */
    public record Extent(long count, long lastId) {
    }

    private final JdbcClient jdbc;

    public FeatureReader(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Rows with an id above `after`. As fast for the last page as for the first. */
    public Slice after(FeatureFilter filter, long after, int limit) {
        Map<String, Object> params = params(filter);
        params.put("after", after);
        params.put("limit", limit + 1);
        return Slice.of(read(where(filter) + " AND f.id > :after ORDER BY f.id LIMIT :limit", params), limit);
    }

    /** All rows if there are at most `limit`, in id order. If there are more, any `limit` of them. */
    public Slice upTo(FeatureFilter filter, int limit) {
        Map<String, Object> params = params(filter);
        params.put("limit", limit + 1);
        // Without ORDER BY, or a small box could be searched for by walking through every id in the table.
        List<FeatureRow> rows = new ArrayList<>(read(where(filter) + " LIMIT :limit", params));
        rows.sort(Comparator.comparingLong(FeatureRow::id));
        return Slice.of(rows, limit);
    }

    /** Skips rows by number. The database still walks over all skipped rows. */
    public Slice skipping(FeatureFilter filter, int offset, int limit) {
        Map<String, Object> params = params(filter);
        params.put("offset", offset);
        params.put("limit", limit + 1);
        return Slice.of(read(where(filter) + " ORDER BY f.id LIMIT :limit OFFSET :offset", params), limit);
    }

    /** Like after(), but stops at `lastId`, so rows added since then are left out. */
    public List<FeatureRow> between(FeatureFilter filter, long after, long lastId, int limit) {
        Map<String, Object> params = params(filter);
        params.put("after", after);
        params.put("lastId", lastId);
        params.put("limit", limit);
        return read(where(filter) + " AND f.id > :after AND f.id <= :lastId ORDER BY f.id LIMIT :limit", params);
    }

    public Extent extent(FeatureFilter filter) {
        return jdbc.sql("SELECT count(*) AS n, COALESCE(max(f.id), 0) AS last_id FROM spatial_features f" + where(filter))
                .params(params(filter))
                .query((rs, i) -> new Extent(rs.getLong("n"), rs.getLong("last_id")))
                .single();
    }

    private List<FeatureRow> read(String rest, Map<String, Object> params) {
        return jdbc.sql("SELECT " + FeatureRow.COLUMNS + " FROM spatial_features f" + rest)
                .params(params).query(FeatureRow::read).list();
    }

    /** Only fixed text goes into the SQL; every value is bound. */
    private static String where(FeatureFilter filter) {
        return " WHERE 1 = 1"
                + (filter.layer() == null ? "" : " AND f.layer_code = :layer")
                + (filter.box() == null ? "" : " AND f.longitude BETWEEN :minLon AND :maxLon AND f.latitude BETWEEN :minLat AND :maxLat");
    }

    private static Map<String, Object> params(FeatureFilter filter) {
        Map<String, Object> params = new HashMap<>();
        if (filter.layer() != null) {
            params.put("layer", filter.layer());
        }
        if (filter.box() != null) {
            params.put("minLon", filter.box().minLon());
            params.put("minLat", filter.box().minLat());
            params.put("maxLon", filter.box().maxLon());
            params.put("maxLat", filter.box().maxLat());
        }
        return params;
    }
}
