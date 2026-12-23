-- DELETE, not TRUNCATE: readers keep seeing the old overview until this commits.
DELETE FROM spatial_feature_overview;

-- Points are read once, for zoom 12. One zoom out halves the cell number, so the rest comes from that result.
WITH base AS MATERIALIZED (
    SELECT floor((ST_X(geom) + 20037508.342789244) / (40075016.685578488 / (4096 * 32)))::integer AS gx,
           floor((20037508.342789244 - ST_Y(geom)) / (40075016.685578488 / (4096 * 32)))::integer AS gy,
           layer_code,
           count(*) AS n
    FROM spatial_features
    GROUP BY 1, 2, 3
)
INSERT INTO spatial_feature_overview (z, tx, ty, gx, gy, layer_code, n)
SELECT z, (gx >> (12 - z)) >> 5, (gy >> (12 - z)) >> 5, gx >> (12 - z), gy >> (12 - z), layer_code, sum(n)
FROM base CROSS JOIN generate_series(0, 12) AS z
GROUP BY z, gx >> (12 - z), gy >> (12 - z), layer_code;
