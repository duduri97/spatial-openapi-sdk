/**
 * SpatialMapSDK — Lightweight JavaScript SDK for Spatial OpenAPI
 * Supports CRS transformation (EPSG:4326 / 3857 / 5179 / 5186), GeoJSON layer queries,
 * published QA safety-zone layers, radius search, shape analysis, and 2D OpenLayers map mounting.
 */
(function (global) {
  'use strict';

  class SpatialMapSDK {
    constructor(options = {}) {
      this.baseUrl = (options.baseUrl || '').replace(/\/$/, '');
      this.apiKey = options.apiKey || '';
      if (!this.apiKey) {
        throw new Error('SpatialMapSDK requires an apiKey');
      }
    }

    async _request(path, params = {}, body) {
      const qs = new URLSearchParams();
      Object.entries(params).forEach(([k, v]) => {
        if (v !== undefined && v !== null && v !== '') {
          qs.set(k, String(v));
        }
      });
      const query = qs.toString() ? `?${qs.toString()}` : '';
      const res = await fetch(`${this.baseUrl}${path}${query}`, {
        headers: { 'X-API-Key': this.apiKey, ...(body && { 'Content-Type': 'application/json' }) },
        ...(body && { method: 'POST', body: JSON.stringify(body) })
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        const err = new Error(data.message || `Request failed (${res.status})`);
        err.status = res.status;
        err.code = data.code;
        throw err;
      }
      return data;
    }

    transform({ x, y, from = 'EPSG:4326', to = 'EPSG:3857' }) {
      return this._request('/openapi/v1/transform', { x, y, from, to });
    }

    transformLocalOrigin({ lon, lat, elevation = 0, anchorLon = 126.978, anchorLat = 37.5665, crs = 'EPSG:5179' }) {
      return this._request('/openapi/v1/transform/local-origin', {
        lon, lat, elevation, anchorLon, anchorLat, crs
      });
    }

    getOgcCollectionItems(collectionId = 'spatial-features', { crs = 'EPSG:4326', bbox, limit = 50, offset, after, layer } = {}) {
      return this._request(`/openapi/ogc/collections/${encodeURIComponent(collectionId)}/items`, {
        crs, bbox, limit, offset, after, layer
      });
    }

    getLayers() {
      return this._request('/openapi/v1/layers');
    }

    getFeaturesGeoJson({ layer, minLon, minLat, maxLon, maxLat, limit } = {}) {
      return this._request('/openapi/v1/features/geojson', {
        layer, minLon, minLat, maxLon, maxLat, limit
      });
    }

    getPublishedLayerGeoJson(layer = 'equipment-safety-zones') {
      return this._request(`/openapi/v1/published-layers/${encodeURIComponent(layer)}/geojson`);
    }

    findNearby({ lon, lat, radiusMeters = 3000, layer, limit } = {}) {
      return this._request('/openapi/v1/features/nearby', {
        lon, lat, radiusMeters, layer, limit
      });
    }

    /** Area, length, centroid and a point inside a GeoJSON geometry. */
    measure(geometry) {
      return this._request('/openapi/v1/analysis/measure', {}, { geometry });
    }

    buffer(geometry, distanceMeters) {
      return this._request('/openapi/v1/analysis/buffer', {}, { geometry, distanceMeters });
    }

    /** What two GeoJSON geometries have in common, or how far they are apart. */
    overlay(a, b) {
      return this._request('/openapi/v1/analysis/overlay', {}, { a, b });
    }

    /** Features inside a polygon, edges included. */
    findWithin(geometry, { layer, limit } = {}) {
      return this._request('/openapi/v1/analysis/features-within', {}, { geometry, layer, limit });
    }

    /**
     * Mounts an OpenLayers 2D map instance pre-wired with a GeoJSON vector layer and optional WMS overlay.
     */
    mount2DMap(target, options = {}) {
      if (!global.ol) {
        throw new Error('OpenLayers (window.ol) must be loaded before calling mount2DMap()');
      }
      const ol = global.ol;
      const centerLonLat = options.center || [126.9780, 37.5665];
      const zoom = options.zoom || 13;
      const vectorSource = new ol.source.Vector();
      const vectorLayer = new ol.layer.Vector({ source: vectorSource });
      const layers = [new ol.layer.Tile({ source: new ol.source.OSM() })];

      if (options.includeWms) {
        layers.push(new ol.layer.Image({
          source: new ol.source.ImageWMS({
            url: `${this.baseUrl}/geoserver/spatial/wms`,
            params: { LAYERS: 'spatial:spatial_features', FORMAT: 'image/png', TRANSPARENT: true }
          }),
          opacity: 0.85
        }));
      }
      layers.push(vectorLayer);

      const map = new ol.Map({
        target,
        layers,
        view: new ol.View({ center: ol.proj.fromLonLat(centerLonLat), zoom })
      });

      return {
        map,
        vectorSource,
        loadLayer: async (layerCode) => {
          const geojson = await this.getFeaturesGeoJson({ layer: layerCode });
          vectorSource.clear();
          vectorSource.addFeatures(new ol.format.GeoJSON().readFeatures(geojson, {
            dataProjection: 'EPSG:4326',
            featureProjection: 'EPSG:3857'
          }));
          return geojson;
        }
      };
    }
  }

  if (typeof module !== 'undefined' && module.exports) {
    module.exports = SpatialMapSDK;
  } else {
    global.SpatialMapSDK = SpatialMapSDK;
  }
})(typeof window !== 'undefined' ? window : globalThis);
