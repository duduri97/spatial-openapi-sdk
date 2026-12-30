-- What the database does to count the points in a polygon: the whole polygon, then the polygon in pieces.
-- Same statements as PostgisFeaturesWithin, without the first rows. Second run of each, so the pages are in memory.
\set ON_ERROR_STOP on
\pset format unaligned
\pset tuples_only on
CREATE TEMP TABLE shape AS
WITH jagged AS (
    SELECT v.name, ST_MakePolygon(ST_MakeLine(ST_MakePoint(v.lon + r * cos(a), v.lat + r * sin(a)) ORDER BY i)) AS g
    FROM (VALUES ('wide, 5,000 corners', 127.0, 37.4, 0.38, 5000)) v(name, lon, lat, radius, corners)
    CROSS JOIN LATERAL generate_series(0, v.corners) i
    CROSS JOIN LATERAL (SELECT 2 * pi() * (i % v.corners) / v.corners AS a) angle
    CROSS JOIN LATERAL (SELECT v.radius * (1 + 0.1 * sin(40 * a) + 0.05 * sin(97 * a)) AS r) radius
    GROUP BY v.name)
SELECT name, ST_SetSRID(g, 4326) AS g FROM jagged
UNION ALL
SELECT 'thin diagonal, 4 corners', ST_GeomFromText('POLYGON((126.60 37.00,126.62 37.00,127.50 37.80,127.48 37.80,126.60 37.00))', 4326);

\set point 'ST_SetSRID(ST_MakePoint(f.longitude, f.latitude), 4326)'
\set ask 'EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF)'
SELECT name AS shape, ST_XMin(g) AS x1, ST_YMin(g) AS y1, ST_XMax(g) AS x2, ST_YMax(g) AS y2, greatest(ST_XMax(g) - ST_XMin(g), ST_YMax(g) - ST_YMin(g)) / 512 AS edge, encode(ST_AsBinary(g), 'hex') AS wkb FROM shape WHERE name LIKE 'thin%' \gset
\echo '###' :shape 'whole'
:ask WITH area AS MATERIALIZED (SELECT ST_GeomFromWKB(decode(:'wkb', 'hex'), 4326) AS g)
SELECT f.layer_code, count(*) FROM area CROSS JOIN spatial_features f
WHERE f.geom && ST_Expand(ST_Transform(ST_MakeEnvelope(:x1, :y1, :x2, :y2, 4326), 3857), 0.001) AND ST_Intersects(area.g, :point) GROUP BY 1;
\echo '###' :shape 'in pieces'
:ask WITH area AS MATERIALIZED (SELECT ST_Subdivide(ST_Segmentize(ST_GeomFromWKB(decode(:'wkb', 'hex'), 4326), :edge), 128) AS g),
hit AS MATERIALIZED (SELECT DISTINCT f.id, f.layer_code FROM area JOIN spatial_features f
  ON f.geom && ST_Expand(ST_Transform(ST_Envelope(area.g), 3857), 0.001) AND ST_Intersects(area.g, :point))
SELECT layer_code, count(*) FROM hit GROUP BY 1;
SELECT name AS shape, ST_XMin(g) AS x1, ST_YMin(g) AS y1, ST_XMax(g) AS x2, ST_YMax(g) AS y2, greatest(ST_XMax(g) - ST_XMin(g), ST_YMax(g) - ST_YMin(g)) / 512 AS edge, encode(ST_AsBinary(g), 'hex') AS wkb FROM shape WHERE name LIKE 'wide%' \gset
\echo '###' :shape 'whole'
\o /dev/null
WITH area AS MATERIALIZED (SELECT g FROM shape WHERE name LIKE 'wide%')
SELECT count(*) FROM area CROSS JOIN spatial_features f
WHERE f.geom && ST_Expand(ST_Transform(ST_MakeEnvelope(:x1, :y1, :x2, :y2, 4326), 3857), 0.001) AND ST_Intersects(area.g, :point);
\o
:ask WITH area AS MATERIALIZED (SELECT g FROM shape WHERE name LIKE 'wide%')
SELECT f.layer_code, count(*) FROM area CROSS JOIN spatial_features f
WHERE f.geom && ST_Expand(ST_Transform(ST_MakeEnvelope(:x1, :y1, :x2, :y2, 4326), 3857), 0.001) AND ST_Intersects(area.g, :point) GROUP BY 1;
\echo '###' :shape 'in pieces'
:ask WITH area AS MATERIALIZED (SELECT ST_Subdivide(ST_Segmentize(g, greatest(ST_XMax(g) - ST_XMin(g), ST_YMax(g) - ST_YMin(g)) / 512), 128) AS g FROM shape WHERE name LIKE 'wide%'),
hit AS MATERIALIZED (SELECT DISTINCT f.id, f.layer_code FROM area JOIN spatial_features f
  ON f.geom && ST_Expand(ST_Transform(ST_Envelope(area.g), 3857), 0.001) AND ST_Intersects(area.g, :point))
SELECT layer_code, count(*) FROM hit GROUP BY 1;
-- An area at sea without a point, asked as the application asks. The guess is far too high, and that decides about JIT.
\set hit 'hit AS MATERIALIZED (SELECT DISTINCT f.id, f.layer_code FROM area JOIN spatial_features f ON f.geom && ST_Expand(ST_Transform(ST_Envelope(area.g), 3857), 0.001) AND ST_Intersects(area.g, ST_SetSRID(ST_MakePoint(f.longitude, f.latitude), 4326)))'
\echo '### sea in pieces, JIT as it comes'
SHOW jit;
EXPLAIN (ANALYZE, TIMING OFF) WITH area AS MATERIALIZED (SELECT ST_Subdivide(ST_Segmentize(ST_MakeEnvelope(124.4, 36.3, 124.6, 36.5, 4326), 0.0004), 128) AS g), :hit
SELECT layer_code, count(*) FROM hit GROUP BY 1;
SET jit = off;
\echo '### sea in pieces, JIT off'
EXPLAIN (ANALYZE, TIMING OFF) WITH area AS MATERIALIZED (SELECT ST_Subdivide(ST_Segmentize(ST_MakeEnvelope(124.4, 36.3, 124.6, 36.5, 4326), 0.0004), 128) AS g), :hit
SELECT layer_code, count(*) FROM hit GROUP BY 1;
\echo '### pieces per shape'
SELECT name || ': ' || ST_NPoints(g) || ' positions, ' || (SELECT count(*) FROM ST_Subdivide(ST_Segmentize(g, greatest(ST_XMax(g) - ST_XMin(g), ST_YMax(g) - ST_YMin(g)) / 512), 128)) || ' pieces' FROM shape;
