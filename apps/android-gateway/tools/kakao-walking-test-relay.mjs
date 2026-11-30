import { constants } from 'node:fs';
import { lstat, open, unlink, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

const HOST = '127.0.0.1';
const DEFAULT_PORT = 18872;
const WALKING = '/api/navigation/walking';
const SEARCH = '/api/navigation/destinations/search';
const KAKAO = 'https://dapi.kakao.com';
// OSRM shares the relay's network namespace; no client data leaves the local routing stack.
const OSRM = 'http://127.0.0.1:18873';
const OSM_PROVIDER = 'osm_osrm';
const OSM_START_RADIUS_M = 12;
// Installed APKs validate this protocol value; the actual Kakao routing mode is independent.
const WIRE_PRIORITY = 'ACCESSIBLE';
const KAKAO_ROUTE_MODE = 'BROAD_FIRST';
const CLI_REJECT_STAIRS = false;
const MAX_KEY_BYTES = 1024;
const MAX_BODY_BYTES = 4096;
const DEADLINE_MS = 7000;
const CAPTURE_ARM_MAX_AGE_MS = 6 * 60 * 60 * 1000;
const CLI_CAPTURE_DIRECTORY = '/dev/shm/walkmate-kakao-route-capture';
const MAX_INT = 0x7fffffff;
const MAX_ROUTE_POINTS = 8192;
const MAX_ROUTE_STEPS = 1024;
const MAX_ROUTE_GUIDES = 1024;
const MAX_RESULTS = 10;
const EARTH_RADIUS_M = 6_371_000;
const RAD = Math.PI / 180;
const STRONG_TURN_DEG = 60;
const MIN_CLOCK_TURN_DEG = 30;
const NO_ROUTE_STATUSES = new Set([
  'SAME_POINT', 'START_LINK_NOT_FOUND', 'END_LINK_NOT_FOUND',
  'TOO_MANY_SEARCH_LINK', 'TOO_FAR_AWAY', 'ROUTE_RESULT_NOT_FOUND',
]);
const DECIMAL = /^[+-]?(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?$/;
const INVALID_TEXT = /[\p{Cc}\p{Cf}\p{Cs}]/u;

class RelayError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

function invalidUpstream() {
  return new RelayError(502, 'invalid_kakao_response');
}

function json(response, status, value, headers = {}) {
  if (response.writableEnded || response.destroyed) return;
  const body = JSON.stringify(value);
  response.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'content-length': Buffer.byteLength(body),
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
    connection: 'close',
    ...headers,
  });
  response.end(body);
}

function failure(response, error, headers) {
  json(response, error.status, { detail: { code: error.code } }, headers);
}

function integer(value, min = 0) {
  return Number.isInteger(value) && value >= min && value <= MAX_INT;
}

function text(value) {
  if (typeof value !== 'string' || value.length > 256 || INVALID_TEXT.test(value)) return undefined;
  return value.trim() || undefined;
}

function point(latitude, longitude) {
  if (!Number.isFinite(latitude) || Math.abs(latitude) > 90 ||
      !Number.isFinite(longitude) || Math.abs(longitude) > 180) return undefined;
  return { latitude, longitude };
}

function decimal(value) {
  return typeof value === 'string' && value.length <= 64 && DECIMAL.test(value) ? Number(value) : NaN;
}

function samePoint(a, b) {
  return a.latitude === b.latitude && a.longitude === b.longitude;
}

function longitudeDelta(a, b) {
  const delta = b.longitude - a.longitude;
  return delta > 180 ? delta - 360 : delta < -180 ? delta + 360 : delta;
}

function distanceM(a, b) {
  const haversine = Math.sin((b.latitude - a.latitude) * RAD / 2) ** 2 +
    Math.cos(a.latitude * RAD) * Math.cos(b.latitude * RAD) *
    Math.sin(longitudeDelta(a, b) * RAD / 2) ** 2;
  return 2 * EARTH_RADIUS_M * Math.asin(Math.sqrt(Math.min(1, Math.max(0, haversine))));
}

async function loadKey(envKey, keyFile, signal) {
  let key = envKey?.trim();
  if (!key && keyFile) {
    try {
      const file = await open(keyFile, constants.O_RDONLY | (constants.O_NONBLOCK ?? 0));
      try {
        const stats = await file.stat();
        if (stats.isFile() && stats.size <= MAX_KEY_BYTES) {
          const bytes = Buffer.alloc(MAX_KEY_BYTES + 1);
          let size = 0;
          while (size < bytes.length) {
            signal.throwIfAborted();
            const { bytesRead } = await file.read(bytes, size, bytes.length - size, size);
            if (bytesRead === 0) break;
            size += bytesRead;
          }
          if (size <= MAX_KEY_BYTES) key = bytes.toString('utf8', 0, size).trim();
        }
      } finally {
        await file.close();
      }
    } catch {
      // A missing, invalid or unreadable credential never exposes its path or contents.
    }
  }
  signal.throwIfAborted();
  if (!/^[A-Za-z0-9_-]{1,256}$/.test(key ?? '')) {
    throw new RelayError(503, 'kakao_rest_api_key_missing');
  }
  return key;
}

function readRequestBody(request, signal) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    function finish(error) {
      request.off('data', onData).off('end', onEnd);
      signal.removeEventListener('abort', onAbort);
      if (error) {
        request.pause();
        reject(error);
      } else {
        resolve(Buffer.concat(chunks, size));
      }
    }
    function onData(chunk) {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) finish(new RelayError(413, 'request_body_too_large'));
      else chunks.push(chunk);
    }
    function onEnd() { finish(); }
    function onAbort() { finish(signal.reason); }
    if (signal.aborted) return onAbort();
    signal.addEventListener('abort', onAbort, { once: true });
    request.on('data', onData).on('end', onEnd);
  });
}

function parseJson(bytes, error) {
  try {
    return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
  } catch {
    throw error;
  }
}

async function fetchKakao(fetchImpl, path, params, key, signal, limit, onBody) {
  const url = new URL(path, KAKAO);
  url.search = new URLSearchParams(params).toString();
  signal.throwIfAborted();
  let result;
  try {
    result = await fetchImpl(url, {
      method: 'GET', redirect: 'manual', signal,
      headers: { accept: 'application/json', authorization: `KakaoAK ${key}` },
    });
  } catch {
    signal.throwIfAborted();
    throw new RelayError(502, 'kakao_provider_error');
  }
  const providerError = new RelayError(502, 'kakao_provider_error');
  const badRequest = result.status === 400;
  if (badRequest) limit = Math.min(limit, 8192);
  const invalidBody = badRequest ? providerError : invalidUpstream();
  const declaredSize = Number(result.headers.get('content-length'));
  if ((!badRequest && result.status !== 200) || !result.body || declaredSize > limit) {
    void result.body?.cancel().catch(() => {});
    if (result.status === 401 || result.status === 403) throw new RelayError(502, 'kakao_upstream_auth_failed');
    if (result.status === 429) throw new RelayError(429, 'kakao_rate_limited');
    if (result.status === 408 || result.status === 504) throw new RelayError(504, 'kakao_timeout');
    if (!badRequest && result.status !== 200) throw providerError;
    throw invalidBody;
  }
  const body = await readUpstreamBody(result, signal, limit, invalidBody);
  onBody?.(result.status, body);
  const payload = parseJson(body, invalidBody);
  if (badRequest) {
    // Kakao also reports quota/billing and credential failures as documented HTTP 400 codes.
    if (payload?.code === -10 || payload?.code === -11) throw new RelayError(429, 'kakao_rate_limited');
    if (payload?.code === -401 || payload?.code === -903) throw new RelayError(502, 'kakao_upstream_auth_failed');
    if (payload?.code === -603) throw new RelayError(504, 'kakao_timeout');
    throw providerError;
  }
  return payload;
}

async function readUpstreamBody(result, signal, limit, invalidBody) {
  if (!result.body || Number(result.headers.get('content-length')) > limit) {
    void result.body?.cancel().catch(() => {});
    throw invalidBody;
  }
  const reader = result.body.getReader();
  const chunks = [];
  let size = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.byteLength;
      if (size > limit) throw invalidBody;
      chunks.push(value);
    }
  } catch {
    void reader.cancel().catch(() => {});
    signal.throwIfAborted();
    throw invalidBody;
  } finally {
    reader.releaseLock();
  }
  return Buffer.concat(chunks, size);
}

async function fetchOsrm(fetchImpl, origin, destination, signal) {
  const coordinates = `${origin.longitude},${origin.latitude};${destination.longitude},${destination.latitude}`;
  const url = new URL(`/route/v1/driving/${coordinates}`, OSRM);
  url.search = new URLSearchParams({
    overview: 'false', geometries: 'geojson', steps: 'true', radiuses: `${OSM_START_RADIUS_M};unlimited`,
  });
  const providerError = new RelayError(502, 'osm_provider_error');
  let result;
  try {
    result = await fetchImpl(url, { method: 'GET', redirect: 'error', signal, headers: { accept: 'application/json' } });
  } catch {
    signal.throwIfAborted();
    throw providerError;
  }
  if (result.status !== 200 && result.status !== 400) {
    void result.body?.cancel().catch(() => {});
    throw providerError;
  }
  const invalid = new RelayError(502, 'invalid_osm_response');
  const payload = parseJson(await readUpstreamBody(result, signal, result.status === 200 ? 2 * 1024 * 1024 : 8192, invalid), invalid);
  if (payload?.code === 'NoRoute' || payload?.code === 'NoSegment') throw new RelayError(422, 'route_unavailable');
  if (result.status !== 200 || payload?.code !== 'Ok') throw invalid;
  return payload;
}

function searchInput(params) {
  const invalid = new RelayError(400, 'destination_query_invalid');
  for (const name of ['query', 'limit', 'origin_lat', 'origin_lng']) {
    if (params.getAll(name).length > 1) throw invalid;
  }
  const query = params.get('query')?.replace(/[\u0009-\u000d\u0085\p{Z}]+/gu, ' ').trim();
  if (!query || [...query].length > 80 || INVALID_TEXT.test(query)) throw invalid;
  const rawLimit = params.get('limit') ?? String(MAX_RESULTS);
  const limit = Number(rawLimit);
  if (!/^(?:[1-9]|10)$/.test(rawLimit)) throw invalid;
  let origin;
  if (params.has('origin_lat') || params.has('origin_lng')) {
    origin = point(decimal(params.get('origin_lat')), decimal(params.get('origin_lng')));
    if (!origin) throw invalid;
  }
  return { query, limit, origin };
}

function normalizeSearch(data, limit, origin, isAddress) {
  if (!Array.isArray(data?.documents) || data.documents.length > limit) throw invalidUpstream();
  const ids = new Set();
  const results = [];
  for (const item of data.documents) {
    const location = point(decimal(item?.y), decimal(item?.x));
    const name = text(isAddress ? item?.address_name : item?.place_name);
    if (!location || !name) continue;
    const id = isAddress ? `address:${location.longitude},${location.latitude}:${name}` : text(item?.id);
    if (!id || ids.has(id)) continue;
    ids.add(id);
    results.push({
      id, name, point: { ...location, name },
      address: text(isAddress ? item.address?.address_name : item.address_name),
      road_address: text(isAddress ? item.road_address?.address_name : item.road_address_name),
      category: isAddress ? undefined : text(item.category_name),
      result_type: isAddress ? 'address' : 'poi',
      // Measured from the selected WGS84 point, not Kakao's unlabeled distance or a walking estimate.
      distance_m: origin ? Math.round(distanceM(origin, location)) : undefined,
      distance_source: origin ? 'straight_line' : undefined,
    });
  }
  return {
    results,
    total_count: integer(data.meta?.total_count) ? data.meta.total_count : undefined,
    more_results_available: typeof data.meta?.is_end === 'boolean' ? !data.meta.is_end : undefined,
  };
}

async function searchKakao(fetchImpl, { query, limit, origin }, key, signal) {
  const params = { query, size: String(limit) };
  const keyword = await fetchKakao(fetchImpl, '/v2/local/search/keyword.json', {
    ...params, ...(origin ? { x: origin.longitude, y: origin.latitude } : {}),
  }, key, signal, 128 * 1024);
  let search = normalizeSearch(keyword, limit, origin, false);
  if (keyword.documents.length === 0) {
    // Keyword search does not resolve every road-name or jibun address.
    const address = await fetchKakao(fetchImpl, '/v2/local/search/address.json', params, key, signal, 128 * 1024);
    search = normalizeSearch(address, limit, origin, true);
  }
  return { schema_version: 'walksafe.destination_search.v1', provider: 'kakao_local', provider_result_code: 0, query, ...search };
}

function usesStairs(guidance) {
  if (typeof guidance !== 'string') return false;
  if (guidance.length > 1024) throw invalidUpstream();
  // Only explicit traversal, not a landmark ("계단 앞에서 좌회전") or avoidance.
  // This is a rejection heuristic, never certification that the remaining route is stair-free.
  return guidance.split(/[,.!?;\n]/u).some((part) => {
    const clause = part.trim();
    if (/(?:계단\s*(?:없이|대신)|계단(?:을)?\s*(?:피하|이용하지\s*않)|계단이\s*없|\b(?:avoid|no|without|bypass|do not|don't)\b.*\b(?:stairs?|stairway|staircase)\b)/iu.test(clause)) return false;
    return /^(?:계단(?:만)?|(?:stairs?|stairway|staircase)(?: only)?)$/iu.test(clause) ||
      /계단(?:을|으로|로)?(?:만)?\s*(?:이용|통과|오르|올라|내려|내리|따라|통해|(?:\d+\s*m\s*)?이동)/iu.test(clause) ||
      /\b(?:take|use|climb|ascend|descend|go\s+(?:up|down))\s+(?:the\s+)?(?:stairs?|stairway|staircase)\b/iu.test(clause);
  });
}

function bearing(a, b) {
  const east = longitudeDelta(a, b) * Math.cos((a.latitude + b.latitude) / 2 * RAD);
  return Math.atan2(east, b.latitude - a.latitude);
}

function signedTurn(a, b) {
  const delta = b.heading - a.heading;
  return Math.atan2(Math.sin(delta), Math.cos(delta)) / RAD;
}

function makeGuides(polyline, steps, edges, prefix, summaryDistance, clockTurns) {
  const strongTurns = new Map();
  const shallowTurns = new Map();
  function addTurn(at, delta, shallowOnly = false) {
    const angle = Math.abs(delta);
    if (angle < (clockTurns ? MIN_CLOCK_TURN_DEG : STRONG_TURN_DEG) ||
        (shallowOnly && angle >= STRONG_TURN_DEG)) return;
    // Old clients retain their original path and maneuver semantics.
    const hour = clockTurns ? (12 + Math.sign(delta) * Math.round(angle / 30)) % 12 : null;
    const family = (clockTurns ? hour === 6 : angle >= 150) ? 14 : delta < 0 ? 12 : 13;
    const type = hour == null || hour === 6 || hour === 3 || hour === 9 ? family
      : hour <= 2 ? 18 : hour <= 5 ? 19 : hour <= 8 ? 16 : 17;
    const turns = angle < STRONG_TURN_DEG ? shallowTurns : strongTurns;
    if (!turns.has(at) || family === 14) turns.set(at, { type, hour, family });
  }

  // A tiny connector can hide a real turn from an adjacent-edge check. Mirror
  // the Android validator's step boundaries and both short/long heading runs.
  for (let index = 1; index < steps.length; index++) {
    const before = steps[index - 1];
    const after = steps[index];
    if (prefix[before.end] - prefix[before.start] < 10 || prefix[after.end] - prefix[after.start] < 10) continue;
    let incoming = before.end - 1;
    let outgoing = after.start;
    while (incoming >= before.start && edges[incoming].length < 1) incoming--;
    while (outgoing < after.end && edges[outgoing].length < 1) outgoing++;
    if (incoming >= before.start && outgoing < after.end) {
      addTurn(before.end, signedTurn(edges[incoming], edges[outgoing]));
    }
  }
  function headingRuns(minimumEdgeLength, angleThreshold = STRONG_TURN_DEG) {
    let run, previousRun;
    function completeRun() {
      if (previousRun?.length >= 10 && run?.length >= 10 && prefix[run.first.at] - prefix[previousRun.last.at + 1] <= 5) {
        addTurn(previousRun.last.at + 1, signedTurn(previousRun.last, run.first), angleThreshold < STRONG_TURN_DEG);
      }
      previousRun = run;
    }
    for (const edge of edges) {
      if (edge.length <= 0 || edge.length < minimumEdgeLength) continue;
      if (!run || prefix[edge.at] - prefix[run.last.at + 1] > 5 || Math.abs(signedTurn(run.last, edge)) >= angleThreshold) {
        completeRun();
        run = { first: edge, last: edge, length: edge.length };
      } else {
        run.last = edge;
        run.length += edge.length;
      }
    }
    completeRun();
  }
  headingRuns(1);
  headingRuns(0);
  if (clockTurns) headingRuns(1, MIN_CLOCK_TURN_DEG);

  // A shallow vertex on a short seam must not duplicate a confirmed stronger turn.
  const strong = [...strongTurns].sort(([a], [b]) => a - b);
  let nextStrong = 0;
  const extra = [...shallowTurns].sort(([a], [b]) => a - b).filter(([at]) => {
    const position = prefix[at];
    while (nextStrong < strong.length && prefix[strong[nextStrong][0]] < position - 5) nextStrong++;
    return nextStrong === strong.length || prefix[strong[nextStrong][0]] > position + 5;
  });

  const last = polyline.length - 1;
  const maneuvers = [[0, { type: 200 }]];
  for (const [at, turn] of [...strong, ...extra].sort(([a], [b]) => a - b)) {
    const [previousAt, previous] = maneuvers.at(-1);
    if (turn.family !== previous.family || prefix[at] - prefix[previousAt] > 5) maneuvers.push([at, turn]);
  }
  maneuvers.push([last, { type: 201 }]);
  if (maneuvers.length > MAX_ROUTE_GUIDES) throw new RelayError(502, 'route_guidance_incomplete');
  return maneuvers.map(([at, { type: turn_type, hour }], index) => {
    const distance_from_start_m = Math.round(prefix[at] / prefix[last] * summaryDistance);
    return { index, point: polyline[at], turn_type, ...(hour == null ? {} : { turn_clock_hour: hour }),
      distance_from_start_m, remaining_distance_m: summaryDistance - distance_from_start_m };
  });
}

function normalizeWalking(data, origin, destination, rejectStairs, clockTurns) {
  if (NO_ROUTE_STATUSES.has(data?.status)) throw new RelayError(422, 'route_unavailable');
  if (data?.status !== 'OK') throw invalidUpstream();
  const { totalDistance, totalTime } = data.route?.properties ?? {};
  return normalizeRoute(data.route?.legs, totalDistance, totalTime, origin, destination, 'kakao_walk', clockTurns, invalidUpstream(),
    (step) => {
      if (rejectStairs && usesStairs(step?.properties?.guidance)) throw new RelayError(422, 'route_stairs_present');
      return { seconds: step?.properties?.time, coordinates: step?.path?.points, distance: step?.properties?.distance };
    });
}

function normalizeOsrm(data, origin, destination) {
  const invalid = new RelayError(502, 'invalid_osm_response');
  const route = data?.routes?.[0];
  const waypoints = data?.waypoints;
  const coordinate = (pair) => Array.isArray(pair) && pair.length === 2 && point(pair[1], pair[0]);
  if (!Array.isArray(data?.routes) || data.routes.length !== 1 ||
      !Array.isArray(route?.legs) || route.legs.length !== 1 ||
      !Array.isArray(waypoints) || waypoints.length !== 2 ||
      !Number.isFinite(route.distance) || !Number.isFinite(route.duration)) throw invalid;
  const start = coordinate(waypoints[0]?.location);
  const end = coordinate(waypoints[1]?.location);
  if (!start || !end) throw invalid;
  if (distanceM(origin, start) > OSM_START_RADIUS_M) throw new RelayError(422, 'route_unavailable');
  const normalized = normalizeRoute(route.legs, Math.round(route.distance), Math.round(route.duration),
    origin, destination, OSM_PROVIDER, true, invalid, (step) => {
      if (step?.mode !== 'walking' || step.geometry?.type !== 'LineString' ||
          !Number.isFinite(step.duration) || step.duration < 0 ||
          !Number.isFinite(step.distance) || step.distance < 0) throw invalid;
      return { seconds: Math.round(step.duration), coordinates: step.geometry.coordinates, distance: step.distance };
    });
  if (!samePoint(start, normalized.polyline[0]) || !samePoint(end, normalized.polyline.at(-1))) throw invalid;
  return normalized;
}

function normalizeRoute(legs, totalDistance, totalTime, origin, destination, provider, clockTurns, invalid, readStep) {
  if (!integer(totalDistance, 1) || !integer(totalTime, 1) || !Array.isArray(legs) ||
      legs.length === 0 || legs.length > MAX_ROUTE_STEPS) throw invalid;
  const polyline = [];
  const steps = [];
  const edges = [];
  const prefix = [0];
  let pointCount = 0;
  for (const leg of legs) {
    if (!Array.isArray(leg?.steps) || leg.steps.length === 0 || steps.length + leg.steps.length > MAX_ROUTE_STEPS) {
      throw invalid;
    }
    for (const step of leg.steps) {
      const { seconds, coordinates, distance } = readStep(step);
      if (!integer(seconds) || !Array.isArray(coordinates) || coordinates.length === 0 ||
          pointCount + coordinates.length > MAX_ROUTE_POINTS) throw invalid;
      pointCount += coordinates.length;
      const start = Math.max(0, polyline.length - 1);
      for (let index = 0; index < coordinates.length; index++) {
        const pair = coordinates[index];
        const next = Array.isArray(pair) && pair.length === 2 && point(pair[1], pair[0]);
        if (!next) throw invalid;
        const previous = polyline.at(-1);
        if (previous) {
          if (samePoint(previous, next)) continue;
          // Preserve provider order and require an exact shared vertex across steps and legs.
          // Connecting mismatched points ourselves would create unverifiable walk geometry.
          if (index === 0) throw new RelayError(502, 'route_step_disconnected');
          const length = distanceM(previous, next);
          const at = polyline.length - 1;
          edges.push({ at, length, heading: bearing(previous, next) });
          prefix.push(prefix[at] + length);
        }
        polyline.push(next);
      }
      const end = polyline.length - 1;
      if (end === start && distance !== 0) throw invalid;
      steps.push({ start, end, seconds });
    }
  }
  const geometryDistance = prefix.at(-1);
  if (polyline.length < 2 || geometryDistance <= 0 ||
      totalDistance < geometryDistance * 0.5 - 50 || totalDistance > geometryDistance * 3 + 50) {
    throw new RelayError(502, 'route_geometry_summary_mismatch');
  }
  if (distanceM(origin, polyline[0]) > 100 || distanceM(destination, polyline.at(-1)) > 100) {
    throw new RelayError(502, 'route_endpoint_mismatch');
  }
  return {
    schema_version: 'walksafe.walking_route.v1', provider, provider_result_code: 0,
    priority: WIRE_PRIORITY,
    summary: { distance_m: totalDistance, duration_s: totalTime },
    distance_source: 'provider_total_geometry_scaled',
    polyline,
    steps: steps.map(({ start, end, seconds }, index) => ({
      index, distance_m: Math.round(prefix[end] / geometryDistance * totalDistance) -
        Math.round(prefix[start] / geometryDistance * totalDistance),
      duration_s: seconds, points: polyline.slice(start, end + 1),
    })),
    guide_points: makeGuides(polyline, steps, edges, prefix, totalDistance, clockTurns),
  };
}

async function requestWalking(request, signal) {
  if (Number(request.headers['content-length']) > MAX_BODY_BYTES) throw new RelayError(413, 'request_body_too_large');
  const invalid = new RelayError(400, 'walking_request_invalid');
  const data = parseJson(await readRequestBody(request, signal), invalid);
  const origin = point(data?.origin?.latitude, data?.origin?.longitude);
  const destination = point(data?.destination?.latitude, data?.destination?.longitude);
  const osm = data?.route_provider === OSM_PROVIDER;
  if (!origin || !destination || data.priority !== WIRE_PRIORITY ||
      (Object.hasOwn(data, 'route_provider') && !osm)) throw invalid;
  return { origin, destination, clockTurns: data.turn_clock_hours === true, osm };
}

function configuredPort(value) {
  if (value == null || value === '') return DEFAULT_PORT;
  if (!/^\d{1,5}$/.test(value) || Number(value) < 1 || Number(value) > 65535) throw new Error('invalid relay port');
  return Number(value);
}

// Only a local operator can arm capture. Consume the marker atomically so parallel routes cannot
// overwrite the requested trace. The scratch directory is private and outside any served path.
async function captureWalkingResponse(directory, record, relayStatus, relayBody) {
  const marker = join(directory, 'armed');
  try {
    const armed = await lstat(marker);
    if (!armed.isFile() || Math.floor(armed.mtimeMs) > record.requestedAt) return;
    if (Date.now() - armed.mtimeMs > CAPTURE_ARM_MAX_AGE_MS) return;
    await unlink(marker);
    const { requestedAt, origin, destination, upstreamStatus, body } = record;
    await writeFile(join(directory, 'capture.json'), JSON.stringify({
      request_time_utc: new Date(requestedAt).toISOString(),
      route_request: { origin, destination, route_mode: KAKAO_ROUTE_MODE },
      kakao_http_status: upstreamStatus,
      kakao_body_base64: body.toString('base64'),
      relay_http_status: relayStatus,
      relay_body: relayBody,
    }), { mode: 0o600, flag: 'wx' });
  } catch (error) {
    if (error.code !== 'ENOENT') console.error('Kakao one-shot response capture failed');
  }
}

export function startKakaoWalkingTestRelay({
  env = process.env, port = configuredPort(env.WALKSAFE_KAKAO_RELAY_PORT), fetchImpl = globalThis.fetch,
  captureDirectory, rejectStairs = true,
} = {}) {
  const envKey = env.WALKSAFE_KAKAO_REST_API_KEY;
  const keyFile = env.WALKSAFE_KAKAO_REST_API_KEY_FILE;
  const tailnetHost = env.WALKSAFE_KAKAO_TAILSCALE_HOST;
  const tailnetUser = env.WALKSAFE_KAKAO_TAILSCALE_USER;
  if ((tailnetHost !== undefined || tailnetUser !== undefined) &&
      (!/^[a-z0-9-]+(?:\.[a-z0-9-]+)+\.ts\.net(?::[1-9]\d{0,4})?$/.test(tailnetHost ?? '') ||
       !tailnetUser || /[\s,]/.test(tailnetUser))) {
    throw new Error('Tailscale relay requires its exact HTTPS authority and an allowed tailnet login');
  }
  const server = createServer({
    maxHeaderSize: 8192, headersTimeout: 3000, requestTimeout: 8000,
    connectionsCheckingInterval: 1000, keepAliveTimeout: 1000,
  }, async (request, response) => {
    const requestedAt = Date.now();
    let capture;
    let osm = false;
    const controller = new AbortController();
    const { signal } = controller;
    let timeout = new RelayError(504, 'kakao_timeout');
    const timer = setTimeout(() => {
      controller.abort(timeout);
      failure(response, timeout);
    }, DEADLINE_MS);
    response.once('close', () => {
      clearTimeout(timer);
      controller.abort();
    });
    request.once('error', () => controller.abort());
    try {
      const target = request.url ?? '';
      // The tailnet listener is loopback-only, behind Tailscale Serve. Serve strips client
      // identity headers and injects the authenticated identity before proxying.
      if (tailnetHost && (request.headers['tailscale-user-login'] !== tailnetUser ||
          request.headers['x-forwarded-proto'] !== 'https')) {
        throw new RelayError(403, 'navigation_access_denied');
      }
      const host = tailnetHost ? (request.headers['x-forwarded-host'] ?? request.headers.host) : request.headers.host;
      const expectedHost = tailnetHost ?? `${HOST}:${request.socket.localPort}`;
      if (host !== expectedHost || target.length > 2048 || target.includes('#')) {
        throw new RelayError(400, 'navigation_request_invalid');
      }
      const separator = target.indexOf('?');
      const path = separator < 0 ? target : target.slice(0, separator);
      if (path !== SEARCH && path !== WALKING) throw new RelayError(404, 'navigation_not_found');
      const method = path === SEARCH ? 'GET' : 'POST';
      if (request.method !== method) {
        failure(response, new RelayError(405, 'navigation_method_not_allowed'), { allow: method });
        return;
      }
      let payload;
      if (path === SEARCH) {
        if (request.headers['transfer-encoding'] || Number(request.headers['content-length'] ?? 0) !== 0) {
          throw new RelayError(400, 'navigation_request_invalid');
        }
        const queryString = separator < 0 ? '' : target.slice(separator + 1);
        try { decodeURIComponent(queryString); }
        catch { throw new RelayError(400, 'destination_query_invalid'); }
        const input = searchInput(new URLSearchParams(queryString));
        payload = await searchKakao(fetchImpl, input, await loadKey(envKey, keyFile, signal), signal);
      } else {
        if (separator !== -1) throw new RelayError(400, 'navigation_request_invalid');
        const { origin, destination, clockTurns, osm: useOsm } = await requestWalking(request, signal);
        osm = useOsm;
        if (osm) {
          timeout = new RelayError(504, 'osm_timeout');
          payload = normalizeOsrm(await fetchOsrm(fetchImpl, origin, destination, signal), origin, destination);
        } else {
          const key = await loadKey(envKey, keyFile, signal);
          const onBody = captureDirectory ? (upstreamStatus, body) => {
            capture = { requestedAt, origin, destination, upstreamStatus, body };
          } : undefined;
          const route = await fetchKakao(fetchImpl, '/v2/routing/walk', {
            start_x: origin.longitude, start_y: origin.latitude, end_x: destination.longitude, end_y: destination.latitude,
            input_coord: 'WGS84', output_coord: 'WGS84', route_mode: KAKAO_ROUTE_MODE,
          }, key, signal, 2 * 1024 * 1024, onBody);
          payload = normalizeWalking(route, origin, destination, rejectStairs, clockTurns);
        }
      }
      signal.throwIfAborted();
      if (capture) await captureWalkingResponse(captureDirectory, capture, 200, payload);
      json(response, 200, payload);
    } catch (error) {
      if (!signal.aborted || signal.reason === timeout) {
        const relayError = error instanceof RelayError ? error : new RelayError(502, osm ? 'osm_provider_error' : 'kakao_provider_error');
        if (capture) {
          await captureWalkingResponse(captureDirectory, capture, relayError.status, { detail: { code: relayError.code } });
        }
        failure(response, relayError);
      }
    } finally {
      clearTimeout(timer);
    }
  });
  server.maxConnections = 16;
  return server.listen(port, HOST);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const server = startKakaoWalkingTestRelay({
      captureDirectory: CLI_CAPTURE_DIRECTORY, rejectStairs: CLI_REJECT_STAIRS,
    });
    server.once('listening', () => console.log(`Kakao test relay listening on ${HOST}:${server.address().port}`));
    server.on('error', () => {
      console.error('Kakao test relay failed');
      process.exitCode = 1;
    });
  } catch {
    console.error('Kakao test relay configuration is invalid');
    process.exitCode = 1;
  }
}
