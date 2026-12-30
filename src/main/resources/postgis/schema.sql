CREATE EXTENSION IF NOT EXISTS postgis;

-- Kept in step with longitude/latitude by the database, so the entity does not change.
ALTER TABLE spatial_features
    ADD COLUMN IF NOT EXISTS geom geometry(Point, 3857)
    GENERATED ALWAYS AS (ST_Transform(ST_SetSRID(ST_MakePoint(longitude, latitude), 4326), 3857)) STORED;

CREATE INDEX IF NOT EXISTS idx_spatial_geom ON spatial_features USING gist (geom);

-- Nearby search in real metres. Same expression as PostgisNearbySearch.POSITION.
CREATE INDEX IF NOT EXISTS idx_spatial_geog ON spatial_features
    USING gist (geography(ST_SetSRID(ST_MakePoint(longitude, latitude), 4326)));
-- An index on an expression has no statistics until the table is analyzed.
ANALYZE spatial_features;

-- Counts per grid cell for zoom 0-12. A tile is 32 x 32 cells: gx, gy are cell numbers across the whole world.
CREATE TABLE IF NOT EXISTS spatial_feature_overview (
    z          smallint    NOT NULL,
    tx         integer     NOT NULL,
    ty         integer     NOT NULL,
    gx         integer     NOT NULL,
    gy         integer     NOT NULL,
    layer_code varchar(50) NOT NULL,
    n          bigint      NOT NULL,
    PRIMARY KEY (z, tx, ty, gx, gy, layer_code)
);
