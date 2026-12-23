-- Same rectangle, same rows, three ways to find them. EXPLAIN ANALYZE of the second run of each.
\set ON_ERROR_STOP on
SET max_parallel_workers_per_gather = 0;
DROP TABLE IF EXISTS bench_plans;
CREATE TABLE bench_plans (z int, draw int, method text, node text, row_count bigint, buffers bigint, ms numeric);
DO $$
DECLARE
    t record; m text; q text; j json; e geometry; g geometry; node text;
BEGIN
    FOR t IN SELECT * FROM bench_tiles WHERE draw <= 20 ORDER BY z, draw LOOP
        e := ST_TileEnvelope(t.z, t.x, t.y);
        g := ST_Transform(e, 4326);
        FOREACH m IN ARRAY ARRAY['none', 'btree', 'gist'] LOOP
            PERFORM set_config('enable_indexscan', CASE m WHEN 'none' THEN 'off' ELSE 'on' END, true);
            PERFORM set_config('enable_bitmapscan', CASE m WHEN 'none' THEN 'off' ELSE 'on' END, true);
            IF m = 'gist' THEN
                q := format('SELECT id, name, category, elevation, geom FROM spatial_features WHERE geom && ST_TileEnvelope(%s, %s, %s)', t.z, t.x, t.y);
            ELSE
                q := format('SELECT id, name, category, elevation, longitude, latitude FROM spatial_features WHERE longitude BETWEEN %s AND %s AND latitude BETWEEN %s AND %s',
                            ST_XMin(g), ST_XMax(g), ST_YMin(g), ST_YMax(g));
            END IF;
            EXECUTE 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ' || q INTO j;
            EXECUTE 'EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ' || q INTO j;
            node := j -> 0 -> 'Plan' ->> 'Node Type';
            INSERT INTO bench_plans VALUES (t.z, t.draw, m, node, (j -> 0 -> 'Plan' ->> 'Actual Rows')::numeric,
                (j -> 0 -> 'Plan' ->> 'Shared Hit Blocks')::bigint + (j -> 0 -> 'Plan' ->> 'Shared Read Blocks')::bigint,
                (j -> 0 ->> 'Execution Time')::numeric);
        END LOOP;
    END LOOP;
END $$;

\echo '### DB only (20 tiles per zoom, median)'
\pset format unaligned
\pset fieldsep ' | '
\pset footer off
SELECT z, method, string_agg(DISTINCT node, ', ') AS plan,
       percentile_disc(0.5) WITHIN GROUP (ORDER BY row_count) AS row_count,
       percentile_disc(0.5) WITHIN GROUP (ORDER BY buffers) AS buffers,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY ms)::numeric, 3) AS ms_median, round(max(ms), 3) AS ms_max
FROM bench_plans GROUP BY z, method ORDER BY z, array_position(ARRAY['none', 'btree', 'gist'], method);
-- && compares boxes that the index keeps as float4, about 1 m wide at these coordinates. So it may add points
-- just outside the edge, but must never miss one. Counted here against the exact rectangle.
CREATE TEMP TABLE found AS
SELECT t.z, t.draw, ST_Intersects(f.geom, t.e) AS inside, ST_Distance(f.geom, t.e) AS metres
FROM (SELECT z, draw, ST_TileEnvelope(z, x, y) AS e FROM bench_tiles WHERE draw <= 20) t
JOIN spatial_features f ON f.geom && t.e;
\echo '### same rows? exact rectangle against longitude/latitude (must be 0), then what && added'
SELECT count(*) AS tiles, count(*) FILTER (WHERE f.n <> p.row_count) AS tiles_different
FROM (SELECT z, draw, count(*) FILTER (WHERE inside) AS n FROM found GROUP BY z, draw) f
JOIN bench_plans p USING (z, draw) WHERE p.method = 'btree';
SELECT count(*) AS found, count(*) FILTER (WHERE NOT inside) AS added, count(DISTINCT (z, draw)) FILTER (WHERE NOT inside) AS in_tiles,
       round(max(metres)::numeric, 3) AS farthest_m FROM found;
\echo '### sizes'
SELECT (SELECT count(*) FROM spatial_features) AS points, pg_size_pretty(pg_table_size('spatial_features')) AS table_size,
       pg_size_pretty(pg_relation_size('idx_spatial_bbox')) AS btree, pg_size_pretty(pg_relation_size('idx_spatial_geom')) AS gist,
       (SELECT count(*) FROM spatial_feature_overview) AS overview_rows, pg_size_pretty(pg_total_relation_size('spatial_feature_overview')) AS overview_size;
