-- What the database does for the new questions. Second run of each, so the pages are in memory.
\set ON_ERROR_STOP on
\pset format unaligned
\pset tuples_only on
\set p 'geography(ST_SetSRID(ST_MakePoint(f.longitude, f.latitude), 4326))'
\set here 'geography(ST_SetSRID(ST_MakePoint(127.0, 37.55), 4326))'
\set town 'f.longitude BETWEEN 126.98 AND 127.02 AND f.latitude BETWEEN 37.53 AND 37.57'
\set half 'f.longitude BETWEEN 126.5 AND 128.5 AND f.latitude BETWEEN 35.5 AND 37.5'
\set sea 'f.longitude BETWEEN 124.2 AND 124.9 AND f.latitude BETWEEN 36.0 AND 36.8'
\set ask 'EXPLAIN (ANALYZE, BUFFERS, COSTS OFF, TIMING OFF)'
\echo '### list: half the country'
SELECT * FROM spatial_features f WHERE :half AND f.id > 0 ORDER BY f.id LIMIT 51 \g /dev/null
:ask SELECT * FROM spatial_features f WHERE :half AND f.id > 0 ORDER BY f.id LIMIT 51;
\echo '### list: a town'
SELECT * FROM spatial_features f WHERE :town AND f.id > 0 ORDER BY f.id LIMIT 51 \g /dev/null
:ask SELECT * FROM spatial_features f WHERE :town AND f.id > 0 ORDER BY f.id LIMIT 51;
\echo '### list: sea'
:ask SELECT * FROM spatial_features f WHERE :sea AND f.id > 0 ORDER BY f.id LIMIT 51;
\echo '### nearby: 101 rows around a busy place, radius checked afterwards (used without a layer)'
SELECT * FROM spatial_features f ORDER BY :p <-> :here LIMIT 101 \g /dev/null
:ask SELECT * FROM spatial_features f ORDER BY :p <-> :here LIMIT 101;
\echo '### nearby: 101 rows around a busy place, ST_DWithin 50 km inside'
SELECT * FROM spatial_features f WHERE ST_DWithin(:p, :here, 50000, false) ORDER BY :p <-> :here LIMIT 101 \g /dev/null
:ask SELECT * FROM spatial_features f WHERE ST_DWithin(:p, :here, 50000, false) ORDER BY :p <-> :here LIMIT 101;
\echo '### index sizes'
SELECT relname || ' ' || pg_size_pretty(pg_relation_size(oid)) FROM pg_class WHERE relname IN ('spatial_features', 'spatial_features_pkey', 'idx_spatial_bbox', 'idx_spatial_geom', 'idx_spatial_geog', 'idx_spatial_layer_id') ORDER BY 1;
\echo '### a layer imported last (10,000 rows): index on (layer_code, id), then on (layer_code) only'
BEGIN;
INSERT INTO spatial_features (layer_code, name, category, longitude, latitude, elevation)
SELECT 'LATE', 'L-' || i, 'TEST', 126 + (i % 350) * 0.01, 34.5 + (i % 349) * 0.01, 1 FROM generate_series(1, 10000) i;
ANALYZE spatial_features;
:ask SELECT * FROM spatial_features f WHERE f.layer_code = 'LATE' AND f.id > 0 ORDER BY f.id LIMIT 51;
DROP INDEX idx_spatial_layer_id;
CREATE INDEX IF NOT EXISTS idx_spatial_layer ON spatial_features (layer_code);
:ask SELECT * FROM spatial_features f WHERE f.layer_code = 'LATE' AND f.id > 0 ORDER BY f.id LIMIT 51;
ROLLBACK;
