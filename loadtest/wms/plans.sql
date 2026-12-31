-- What the database does for one wide picture. The queries are those of PointDensity.java and FeatureReader.upTo.
\pset pager off
\set country 'f.longitude BETWEEN 124.9 AND 130.6 AND f.latitude BETWEEN 33.9 AND 38.5'
\set cells 'SELECT CAST(FLOOR((f.longitude + 180) / 360 * 4096) AS integer) AS gx, CAST(FLOOR((1 - LN(TAN(PI() / 4 + RADIANS(f.latitude) / 2)) / PI()) / 2 * 4096) AS integer) AS gy, f.layer_code, count(*) AS n FROM spatial_features f WHERE'
\set grouped 'GROUP BY CAST(FLOOR((f.longitude + 180) / 360 * 4096) AS integer), CAST(FLOOR((1 - LN(TAN(PI() / 4 + RADIANS(f.latitude) / 2)) / PI()) / 2 * 4096) AS integer), f.layer_code ORDER BY gx, gy, layer_code'
\echo ### country, counted now, as it comes
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) :cells :country :grouped;
\echo ### country, counted now, JIT off
SET jit = off;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) :cells :country :grouped;
\echo ### country, counted now, JIT and parallel workers off
SET max_parallel_workers_per_gather = 0;
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF) :cells :country :grouped;
RESET jit;
RESET max_parallel_workers_per_gather;
\echo ### country, kept counts
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) SELECT gx, gy, layer_code, n FROM spatial_feature_overview
WHERE z = 7 AND tx BETWEEN 108 AND 110 AND ty BETWEEN 48 AND 51 AND gx BETWEEN 3468 AND 3535 AND gy BETWEEN 1558 AND 1630
ORDER BY gx, gy, layer_code;
\echo ### 2,001 features of the country
EXPLAIN (ANALYZE, BUFFERS, COSTS OFF) SELECT f.id, f.layer_code, f.name, f.category, f.longitude, f.latitude, f.elevation, f.description
FROM spatial_features f WHERE :country LIMIT 2001;
