-- 1,000,000 synthetic points around Korea: 60% in 20 towns of very different size, 40% spread evenly.
-- Fixed seed, so every run gets the same data. No real facility is in here.
\set ON_ERROR_STOP on
SET max_parallel_workers_per_gather = 0;
DELETE FROM spatial_features;
DROP INDEX IF EXISTS idx_spatial_geom, idx_spatial_geog, idx_spatial_bbox, idx_spatial_layer, idx_spatial_layer_id;
SELECT setseed(0.42);

CREATE TEMP TABLE town AS
WITH w AS (SELECT k, 1.0 / k AS weight FROM generate_series(1, 20) k)
SELECT k,
       CASE k WHEN 1 THEN 127.0 ELSE 126.4 + (k * 0.618034 % 1) * 2.6 END AS lon,
       CASE k WHEN 1 THEN 37.55 ELSE 34.9 + (k * 0.754878 % 1) * 2.6 END AS lat,
       CASE k WHEN 1 THEN 0.12 ELSE 0.05 END AS spread,
       (sum(weight) OVER (ORDER BY k) - weight) / sum(weight) OVER () AS lo,
       sum(weight) OVER (ORDER BY k) / sum(weight) OVER () AS hi
FROM w;

CREATE TEMP TABLE dice AS
SELECT i, random() AS a, random() AS b, random() AS c, random() AS d FROM generate_series(1, 1000000) i;

INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation)
SELECT 'FACILITY', 'F-' || lpad(i::text, 7, '0'), (ARRAY['WATER', 'GAS', 'POWER', 'ROAD', 'SAFETY'])[1 + i % 5],
       CASE WHEN t.k IS NULL THEN 126.0 + c * 3.5 ELSE t.lon + t.spread * sqrt(-2 * ln(1 - c)) * cos(2 * pi() * d) END,
       CASE WHEN t.k IS NULL THEN 34.5 + d * 3.5 ELSE t.lat + t.spread * sqrt(-2 * ln(1 - c)) * sin(2 * pi() * d) END,
       round((b * 100)::numeric, 1)
FROM dice LEFT JOIN town t ON a < 0.6 AND b >= t.lo AND b < t.hi
ORDER BY i;

\timing on
CREATE INDEX idx_spatial_layer_id ON spatial_features (layer_code, id);
CREATE INDEX idx_spatial_bbox ON spatial_features (longitude, latitude);
CREATE INDEX idx_spatial_geom ON spatial_features USING gist (geom);
CREATE INDEX idx_spatial_geog ON spatial_features USING gist (geography(ST_SetSRID(ST_MakePoint(longitude, latitude), 4326)));
BEGIN;
\i src/main/resources/postgis/refresh-overview.sql
COMMIT;
VACUUM ANALYZE spatial_features;
VACUUM ANALYZE spatial_feature_overview;
\timing off

-- Tiles people would look at: 40 random points decide them, so busy places come up more often.
DROP TABLE IF EXISTS bench_tiles;
CREATE TABLE bench_tiles AS
SELECT row_number() OVER (PARTITION BY z ORDER BY md5(p.id::text)) AS draw, z,
       floor((p.longitude + 180) / 360 * (1 << z))::int AS x,
       floor((1 - asinh(tan(radians(p.latitude))) / pi()) / 2 * (1 << z))::int AS y
FROM (SELECT id, longitude, latitude FROM spatial_features ORDER BY md5(id::text) LIMIT 40) p
CROSS JOIN unnest(ARRAY[8, 11, 14, 16]) z;
