import http from 'k6/http';
import { check, sleep } from 'k6';
import { Trend, Counter } from 'k6/metrics';

/**
 * Standard k6 load test script for spatial-openapi-sdk.
 * Usage:
 *   k6 run -e BASE_URL=http://localhost:8080 loadtest/k6-spatial-benchmark.js
 */
const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';

const wmsLatency = new Trend('wms_latency_ms', true);
const mvtLatency = new Trend('mvt_latency_ms', true);
const authLatency = new Trend('auth_login_latency_ms', true);
const telemetryLatency = new Trend('telemetry_latency_ms', true);
const wmsBytes = new Counter('wms_payload_bytes');
const mvtBytes = new Counter('mvt_payload_bytes');

export const options = {
  scenarios: {
    wms_cached_burst: {
      executor: 'constant-vus',
      vus: 50,
      duration: '15s',
      exec: 'wmsGetMap',
    },
    mvt_vector_tiles: {
      executor: 'constant-vus',
      vus: 50,
      duration: '15s',
      startTime: '17s',
      exec: 'mvtVectorTile',
    },
    unified_auth_pbkdf2: {
      executor: 'constant-vus',
      vus: 16,
      duration: '10s',
      startTime: '34s',
      exec: 'unifiedAuthLogin',
    },
    telemetry_ingest: {
      executor: 'constant-vus',
      vus: 50,
      duration: '10s',
      startTime: '46s',
      exec: 'telemetryIngest',
    },
  },
  thresholds: {
    http_req_failed: ['rate<0.01'],
    wms_latency_ms: ['p(95)<150'],
    mvt_latency_ms: ['p(95)<100'],
    telemetry_latency_ms: ['p(95)<150'],
  },
};

export function wmsGetMap() {
  const url = `${BASE_URL}/geoserver/spatial/wms?REQUEST=GetMap&WIDTH=512&HEIGHT=512&CRS=EPSG:3857&BBOX=14120000,4505000,14155000,4530000`;
  const res = http.get(url);
  check(res, { 'WMS status 200': (r) => r.status === 200 });
  wmsLatency.add(res.timings.duration);
  wmsBytes.add(res.body ? res.body.length : 0);
}

export function mvtVectorTile() {
  const url = `${BASE_URL}/tiles/v1/14/13970/6344.mvt`;
  const res = http.get(url);
  check(res, { 'MVT status 200': (r) => r.status === 200 });
  mvtLatency.add(res.timings.duration);
  mvtBytes.add(res.body ? res.body.length : 0);
}

export function unifiedAuthLogin() {
  const payload = JSON.stringify({ loginId: 'operator01', password: 'Spatial#2026!' });
  const res = http.post(`${BASE_URL}/api/auth/login`, payload, {
    headers: { 'Content-Type': 'application/json' },
  });
  check(res, { 'Auth login 200': (r) => r.status === 200 });
  authLatency.add(res.timings.duration);
  sleep(0.05);
}

export function telemetryIngest() {
  const payload = JSON.stringify({
    sessionId: `k6-vu-${__VU}`,
    appId: 'realtime-3d-twin',
    eventType: 'INTERACTION',
    featureKey: '2d_3d_switch',
    pagePath: '/',
    referrer: 'https://github.com/duduri97',
    activeDwellSec: 45,
  });
  const res = http.post(`${BASE_URL}/api/telemetry/events`, payload, {
    headers: { 'Content-Type': 'text/plain' },
  });
  check(res, { 'Telemetry 202': (r) => r.status === 202 });
  telemetryLatency.add(res.timings.duration);
}
