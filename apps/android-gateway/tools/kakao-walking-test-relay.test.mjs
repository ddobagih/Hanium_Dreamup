import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, utimes, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { startKakaoWalkingTestRelay } from './kakao-walking-test-relay.mjs';

const WALK = '/api/navigation/walking';
const SEARCH = '/api/navigation/destinations/search';
const KEY = 'synthetic-kakao-key';
const USER_VALUE = 'private-session-value';
const CLIENT_HEADERS = {
  authorization: `Bearer ${USER_VALUE}`,
  cookie: `session=${USER_VALUE}`,
  'x-walksafe-account-id': USER_VALUE,
  'x-walksafe-session-id': USER_VALUE,
};
const A = [127, 37];
const B = [127, 37.0002];
const C = [126.9998, 37.0002];
const D = [126.9998, 37.0004];
const E = [126.9998, 37.0001];

function point([longitude, latitude]) {
  return { latitude, longitude };
}

function step(points, time, guidance = 'synthetic raw provider instruction') {
  return { properties: { distance: 25, time, guidance }, path: { points } };
}

function route() {
  return {
    status: 'OK',
    route: {
      properties: { totalDistance: 100, totalTime: 61, landingUrl: 'https://map.invalid/raw' },
      legs: [{ steps: [step([A, A, B, C], 18), step([C, D], 21)] }, { steps: [step([D, E], 22)] }],
    },
  };
}

async function listen(t, fetchImpl, env = { WALKSAFE_KAKAO_REST_API_KEY: KEY }, options = {}) {
  const server = startKakaoWalkingTestRelay({ port: 0, env, fetchImpl, ...options });
  await once(server, 'listening');
  t.after(() => new Promise((resolve) => server.close(resolve)));
  assert.equal(server.address().address, '127.0.0.1');
  return `http://127.0.0.1:${server.address().port}`;
}

function requestBody(destination = E) {
  return {
    origin: { ...point(A), name: USER_VALUE }, destination: { ...point(destination), name: USER_VALUE },
    priority: 'ACCESSIBLE', session: USER_VALUE,
  };
}

function walk(base, body = requestBody()) {
  return fetch(base + WALK, {
    method: 'POST', headers: { ...CLIENT_HEADERS, 'content-type': 'application/json' }, body: JSON.stringify(body),
  });
}

function search(base, query = '합성 장소', extra = {}) {
  return fetch(base + SEARCH + '?' + new URLSearchParams({ query, ...extra }), { headers: CLIENT_HEADERS });
}

async function expectError(response, status, code) {
  assert.equal(response.status, status);
  assert.equal(response.headers.get('cache-control'), 'no-store');
  assert.deepEqual(await response.json(), { detail: { code } });
}

test('requires the configured Tailscale identity and HTTPS authority before sending any provider request', async (t) => {
  const host = 'walkmate.example.ts.net:9443';
  const user = 'tester@example.test';
  let calls = 0;
  const base = await listen(t, async () => {
    calls++;
    return Response.json({ documents: [{ id: 'public', place_name: '합성 장소', x: '127', y: '37' }] });
  }, {
    WALKSAFE_KAKAO_REST_API_KEY: KEY,
    WALKSAFE_KAKAO_TAILSCALE_HOST: host,
    WALKSAFE_KAKAO_TAILSCALE_USER: user,
  });
  const headers = { 'tailscale-user-login': user, 'x-forwarded-proto': 'https', 'x-forwarded-host': host };
  const url = `${base}${SEARCH}?query=Station`;
  await expectError(await fetch(url), 403, 'navigation_access_denied');
  await expectError(await fetch(url, { headers: { ...headers, 'tailscale-user-login': 'other@example.test' } }), 403,
    'navigation_access_denied');
  await expectError(await fetch(url, { headers: { ...headers, 'x-forwarded-proto': 'http' } }), 403,
    'navigation_access_denied');
  await expectError(await fetch(url, { headers: { ...headers, 'x-forwarded-host': 'other.example.ts.net:9443' } }),
    400, 'navigation_request_invalid');
  assert.equal(calls, 0);
  const response = await fetch(url, { headers });
  assert.equal(response.status, 200);
  assert.equal((await response.json()).provider, 'kakao_local');
  assert.equal(calls, 1);
});

test('normalizes the ordered WGS84 walk and emits only internal turns', async (t) => {
  const requests = [];
  const base = await listen(t, async (url, options) => {
    requests.push({ url, options });
    const reply = route();
    reply.route.properties.totalTime += requests.length - 1;
    return Response.json(reply);
  });
  const response = await walk(base);
  assert.equal(response.status, 200);
  assert.equal(response.headers.get('cache-control'), 'no-store');
  const data = await response.json();
  assert.equal(data.schema_version, 'walksafe.walking_route.v1');
  assert.equal(data.provider, 'kakao_walk');
  assert.equal(data.provider_result_code, 0);
  assert.equal(data.priority, 'ACCESSIBLE');
  assert.deepEqual(data.summary, { distance_m: 100, duration_s: 61 });
  assert.equal(data.distance_source, 'provider_total_geometry_scaled');
  assert.deepEqual(data.polyline, [A, B, C, D, E].map(point));
  assert.deepEqual(data.steps.map(({ points }) => points), [[A, B, C], [C, D], [D, E]].map((line) => line.map(point)));
  assert.deepEqual(data.steps.map(({ index, duration_s }) => [index, duration_s]), [[0, 18], [1, 21], [2, 22]]);
  assert.equal(data.steps.reduce((sum, { distance_m }) => sum + distance_m, 0), 100);
  assert.deepEqual(data.guide_points.map(({ index, point: position, turn_type }) => [index, position, turn_type]), [
    [0, point(A), 200], [1, point(B), 12], [2, point(C), 13], [3, point(D), 14], [4, point(E), 201],
  ]);
  assert.ok(data.guide_points.every((guide) => !('turn_clock_hour' in guide)));
  assert.equal(data.guide_points[0].distance_from_start_m, 0);
  assert.equal(data.guide_points.at(-1).remaining_distance_m, 0);
  for (const [index, guide] of data.guide_points.entries()) {
    assert.equal(guide.distance_from_start_m + guide.remaining_distance_m, 100);
    if (index) assert.ok(guide.distance_from_start_m > data.guide_points[index - 1].distance_from_start_m);
  }
  assert.doesNotMatch(JSON.stringify(data), /raw provider|facility_type|road_type|landingUrl|private-session/);

  const next = await walk(base, { ...requestBody(), session: 'another-session' });
  assert.equal((await next.json()).summary.duration_s, 62);
  assert.equal(requests.length, 2);
  for (const { url, options } of requests) {
    assert.equal(url.origin, 'https://dapi.kakao.com');
    assert.equal(url.pathname, '/v2/routing/walk');
    assert.deepEqual(Object.fromEntries(url.searchParams), {
      start_x: '127', start_y: '37', end_x: '126.9998', end_y: '37.0001',
      input_coord: 'WGS84', output_coord: 'WGS84', route_mode: 'BROAD_FIRST',
    });
    assert.equal(options.method, 'GET');
    assert.equal(options.redirect, 'manual');
    assert.equal(options.body, undefined);
    assert.deepEqual(options.headers, { accept: 'application/json', authorization: `KakaoAK ${KEY}` });
  }
});

function osrmRoute() {
  const steps = [[A, B], [B, C], [C, D], [D, E], [E, E]].map((coordinates, index) => ({
    mode: 'walking', duration: index === 4 ? 0 : 15.2, distance: index === 4 ? 0 : 25.1,
    geometry: { type: 'LineString', coordinates },
  }));
  return {
    code: 'Ok', waypoints: [{ location: A }, { location: E }],
    routes: [{ distance: 100.4, duration: 60.8, legs: [{ steps }] }],
  };
}

test('explicit OSM walks use only the local foot router and preserve ordinary Kakao search', async (t) => {
  const requests = [];
  const base = await listen(t, async (url, options) => {
    requests.push([url, options.headers]);
    return Response.json(url.hostname === '127.0.0.1' ? osrmRoute() : { documents: [] });
  });
  const response = await walk(base, { ...requestBody(), route_provider: 'osm_osrm' });
  assert.equal(response.status, 200);
  const data = await response.json();
  assert.equal(data.provider, 'osm_osrm');
  assert.equal(data.provider_result_code, 0);
  assert.deepEqual(data.summary, { distance_m: 100, duration_s: 61 });
  assert.deepEqual(data.polyline, [A, B, C, D, E].map(point));
  assert.equal(data.steps.reduce((m, s) => m + s.distance_m, 0), 100);
  assert.deepEqual(data.guide_points.map(({ point: p, turn_type }) => [p, turn_type]), [
    [point(A), 200], [point(B), 12], [point(C), 13], [point(D), 14], [point(E), 201],
  ]);
  const [url, headers] = requests[0];
  assert.equal(url.origin, 'http://127.0.0.1:18873');
  assert.equal(url.pathname, '/route/v1/driving/127,37;126.9998,37.0001');
  assert.equal(url.searchParams.get('radiuses'), '12;unlimited');
  assert.deepEqual(headers, { accept: 'application/json' });
  assert.doesNotMatch(String(url), /private-session|synthetic/);
  assert.equal((await (await search(base)).json()).provider, 'kakao_local');
  assert.ok(requests.slice(1).every(([u, h]) => u.origin === 'https://dapi.kakao.com' && h.authorization === `KakaoAK ${KEY}`));
});

test('OSM routing works without Kakao credentials and never falls back or invents a connector', async (t) => {
  let mode = 'ok';
  const base = await listen(t, async (url) => {
    assert.equal(url.origin, 'http://127.0.0.1:18873');
    if (mode === 'missing') return Response.json({ code: 'NoSegment' }, { status: 400 });
    if (mode === 'down') throw new Error('router offline');
    const data = osrmRoute();
    if (mode === 'far') data.waypoints[0].location = [127, 37.0002];
    if (mode === 'gap') data.routes[0].legs[0].steps[1].geometry.coordinates = [A, C];
    return Response.json(data);
  }, {});
  const body = { ...requestBody(), route_provider: 'osm_osrm' };
  assert.equal((await walk(base, body)).status, 200);
  await expectError(await walk(base, { ...body, route_provider: 'unknown' }), 400, 'walking_request_invalid');
  mode = 'missing';
  await expectError(await walk(base, body), 422, 'route_unavailable');
  mode = 'far';
  await expectError(await walk(base, body), 422, 'route_unavailable');
  mode = 'gap';
  await expectError(await walk(base, body), 502, 'route_step_disconnected');
  mode = 'down';
  await expectError(await walk(base, body), 502, 'osm_provider_error');
});

test('captures one raw walking response privately without changing the forwarded path', async (t) => {
  const directory = await mkdtemp(join(tmpdir(), 'walkmate-kakao-capture-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const marker = join(directory, 'armed');
  const savedPath = join(directory, 'capture.json');
  const original = JSON.stringify(route(), null, 2) + '\n';
  const noRoute = JSON.stringify({ status: 'END_LINK_NOT_FOUND', internalHint: 'provider-only' });
  let walks = 0;
  const base = await listen(t, async (url) => {
    if (url.pathname !== '/v2/routing/walk') return Response.json({ documents: [] });
    return new Response(++walks <= 2 ? original : noRoute);
  }, undefined, { captureDirectory: directory });
  assert.equal((await walk(base)).status, 200);
  await assert.rejects(readFile(savedPath), { code: 'ENOENT' });

  await writeFile(marker, '', { flag: 'wx' });
  assert.equal((await search(base)).status, 200);
  await assert.rejects(readFile(savedPath), { code: 'ENOENT' });
  const response = await walk(base);
  assert.equal(response.status, 200);
  const forwarded = await response.json();
  const saved = await readFile(savedPath, 'utf8');
  const capture = JSON.parse(saved);
  assert.equal(capture.kakao_http_status, 200);
  assert.equal(Buffer.from(capture.kakao_body_base64, 'base64').toString('utf8'), original);
  assert.equal(capture.relay_http_status, response.status);
  assert.deepEqual(capture.relay_body, forwarded);
  assert.deepEqual(capture.route_request, { origin: point(A), destination: point(E), route_mode: 'BROAD_FIRST' });
  assert.doesNotMatch(saved, /private-session-value|synthetic-kakao-key/);
  assert.equal('kakao_body_base64' in forwarded, false);

  await expectError(await walk(base), 422, 'route_unavailable');
  assert.equal(await readFile(savedPath, 'utf8'), saved);
  await assert.rejects(readFile(marker), { code: 'ENOENT' });
});

test('an expired arm does not capture and a fresh arm keeps the provider no-route result', async (t) => {
  const directory = await mkdtemp(join(tmpdir(), 'walkmate-kakao-capture-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const marker = join(directory, 'armed');
  const savedPath = join(directory, 'capture.json');
  const original = { status: 'START_LINK_NOT_FOUND', diagnostic: 'provider-side link rejection' };
  const base = await listen(t, async () => Response.json(original), undefined, { captureDirectory: directory });
  await writeFile(marker, '', { flag: 'wx' });
  await utimes(marker, 1, 1);
  await expectError(await walk(base), 422, 'route_unavailable');
  await assert.rejects(readFile(savedPath), { code: 'ENOENT' });

  const now = new Date();
  await utimes(marker, now, now);
  await expectError(await walk(base), 422, 'route_unavailable');
  const capture = JSON.parse(await readFile(savedPath, 'utf8'));
  assert.equal(capture.kakao_http_status, 200);
  assert.deepEqual(JSON.parse(Buffer.from(capture.kakao_body_base64, 'base64')), original);
  assert.equal(capture.relay_http_status, 422);
  assert.deepEqual(capture.relay_body, { detail: { code: 'route_unavailable' } });
});

test('uses heading runs to recognize a left turn across a short diagonal edge', async (t) => {
  const seam = [126.999997, 37.000203];
  const end = [126.99979, 37.000203];
  const base = await listen(t, async () => Response.json({
    status: 'OK', route: { properties: { totalDistance: 41, totalTime: 40 }, legs: [{ steps: [step([A, B, seam, end], 40)] }] },
  }));
  const response = await walk(base, requestBody(end));
  assert.equal(response.status, 200);
  const data = await response.json();
  assert.deepEqual(data.guide_points.map(({ turn_type }) => turn_type), [200, 12, 201]);
  assert.deepEqual(data.guide_points[1].point, point(B));
});

test('reports the nearest clock for real Kakao bends but does not announce minor deflections', async (t) => {
  let end;
  const base = await listen(t, async () => Response.json({
    status: 'OK', route: { properties: { totalDistance: 45, totalTime: 40 }, legs: [{ steps: [step([A, B, end], 40)] }] },
  }));
  const testCases = [
    [22, null, null], [34, 18, 1], [-34, 17, 11], [62, 18, 2], [-62, 17, 10],
    [91, 13, 3], [-91, 12, 9], [119, 19, 4], [-119, 16, 8],
    [146, 19, 5], [-146, 16, 7], [172, 14, 6],
  ];
  for (const [angle, type, hour] of testCases) {
    const radians = angle * Math.PI / 180;
    end = [B[0] + Math.sin(radians) * .00025, B[1] + Math.cos(radians) * .0002];
    const response = await walk(base, { ...requestBody(end), turn_clock_hours: true });
    assert.equal(response.status, 200);
    const route = await response.json();
    assert.deepEqual(route.guide_points.slice(1, -1).map((g) => [g.turn_type, g.turn_clock_hour, g.point]),
      hour == null ? [] : [[type, hour, point(B)]], `turn=${angle}`);
  }
  end = [B[0] + .00015, B[1] + .00016];
  const legacy = await walk(base, requestBody(end));
  assert.deepEqual((await legacy.json()).guide_points.map((guide) => guide.turn_type), [200, 201]);
});

test('rejects explicit stair traversal without echoing it, not landmark or avoidance text', async (t) => {
  let guidance;
  const base = await listen(t, async () => {
    const reply = route();
    reply.route.legs[1].steps[0].properties.guidance = guidance;
    return Response.json(reply);
  });
  for (const text of ['계단', '계단만 이용하여 올라가세요', '출구에서 계단을 통해 이동', 'Stairs only', 'Take the stairs to the lobby']) {
    guidance = text;
    await expectError(await walk(base), 422, 'route_stairs_present');
  }
  for (const text of ['계단 앞에서 방향 전환', '계단을 이용하지 않고 이동', 'Use the ramp without stairs', 'Do not use the stairs']) {
    guidance = text;
    const response = await walk(base);
    assert.equal(response.status, 200);
    const data = await response.text();
    assert.ok(!data.includes(text));
    assert.doesNotMatch(data, /stair.?free|facility_type/);
  }
});

test('the demo accepts stair geometry with the installed app protocol but still rejects a mismatched endpoint', async (t) => {
  const reply = route();
  reply.route.legs[1].steps[0].properties.guidance = '계단이용';
  const base = await listen(t, async () => Response.json(reply), undefined, { rejectStairs: false });
  const allowed = await walk(base);
  assert.equal(allowed.status, 200);
  const payload = await allowed.json();
  assert.equal(payload.priority, 'ACCESSIBLE');
  assert.deepEqual(payload.polyline, [A, B, C, D, E].map(point));
  await expectError(await walk(base, requestBody([128, 37])), 502, 'route_endpoint_mismatch');
});

test('rejects discontinued, wrongly oriented or invalid provider geometry and normalizes no route', async (t) => {
  let reply;
  const base = await listen(t, async () => Response.json(reply));
  reply = route();
  reply.route.legs[1].steps[0].path.points[0] = [D[0], D[1] + 0.000001];
  await expectError(await walk(base), 502, 'route_step_disconnected');
  reply = route();
  reply.route.legs[0].steps[0].path.points[0] = [A[1], A[0]];
  await expectError(await walk(base), 502, 'invalid_kakao_response');
  reply = route();
  reply.route.legs.reverse();
  await expectError(await walk(base), 502, 'route_step_disconnected');
  reply = route();
  await expectError(await walk(base, requestBody([126.95, 37])), 502, 'route_endpoint_mismatch');
  reply = { status: 'ROUTE_RESULT_NOT_FOUND' };
  await expectError(await walk(base), 422, 'route_unavailable');
});

test('maps keyword results, sending only query and spatial parameters and labeling straight-line distance', async (t) => {
  const base = await listen(t, async (url, options) => {
    assert.equal(url.origin, 'https://dapi.kakao.com');
    assert.equal(url.pathname, '/v2/local/search/keyword.json');
    assert.deepEqual(Object.fromEntries(url.searchParams), { query: '합성 장소', size: '2', x: '127', y: '37' });
    assert.deepEqual(options.headers, { accept: 'application/json', authorization: `KakaoAK ${KEY}` });
    return Response.json({
      documents: [{ id: 'record-1', place_name: '합성 장소', y: '37.0002', x: '127', address_name: '합성동 1', road_address_name: '합성로 1', category_name: '합성 카테고리', distance: '9999', phone: 'private-provider-field' },
        { id: 'bad', place_name: 'invalid location', x: '127', y: 'NaN' }],
      meta: { total_count: 3, is_end: false },
    });
  });
  const response = await search(base, ' 합성   장소 ', { limit: '2', origin_lat: '37', origin_lng: '127', session: USER_VALUE });
  assert.equal(response.status, 200);
  const data = await response.json();
  assert.deepEqual(data, {
    schema_version: 'walksafe.destination_search.v1', provider: 'kakao_local', provider_result_code: 0, query: '합성 장소',
    total_count: 3, more_results_available: true,
    results: [{
      id: 'record-1', name: '합성 장소', point: { ...point(B), name: '합성 장소' }, address: '합성동 1',
      road_address: '합성로 1', category: '합성 카테고리', result_type: 'poi', distance_m: 22, distance_source: 'straight_line',
    }],
  });
});

test('uses the address API only for an empty keyword result and preserves road-name and jibun addresses', async (t) => {
  const paths = [];
  const base = await listen(t, async (url) => {
    paths.push(url.pathname);
    assert.equal(url.searchParams.get('size'), '10');
    if (url.pathname === '/v2/local/search/keyword.json') return Response.json({ documents: [] });
    return Response.json({ documents: [{
      address_name: url.searchParams.get('query'), x: '127', y: '37',
      address: { address_name: '합성동 1' }, road_address: { address_name: '합성로 2' },
    }] });
  });
  for (const query of ['합성로 2', '합성동 1']) {
    const response = await search(base, query);
    assert.equal(response.status, 200);
    const { results: [result] } = await response.json();
    assert.equal(result.result_type, 'address');
    assert.equal(result.name, query);
    assert.deepEqual(result.point, { ...point(A), name: query });
    assert.equal(result.address, '합성동 1');
    assert.equal(result.road_address, '합성로 2');
    assert.equal(result.distance_m, undefined);
  }
  assert.deepEqual(paths, ['/v2/local/search/keyword.json', '/v2/local/search/address.json', '/v2/local/search/keyword.json', '/v2/local/search/address.json']);
});

test('rejects malformed and oversized requests before contacting Kakao', async (t) => {
  let calls = 0;
  const base = await listen(t, async () => { calls++; return Response.json({}); });
  await expectError(await walk(base, { ...requestBody(), priority: 'STAIR_AVOID' }), 400, 'walking_request_invalid');
  await expectError(await walk(base, { ...requestBody(), origin: { latitude: '37', longitude: 127 } }), 400, 'walking_request_invalid');
  await expectError(await walk(base, { ...requestBody(), origin: { latitude: 91, longitude: 127 } }), 400, 'walking_request_invalid');
  await expectError(await walk(base, { ...requestBody(), extra: 'x'.repeat(4100) }), 413, 'request_body_too_large');
  await expectError(await search(base, '합성 장소', { origin_lat: 'Infinity', origin_lng: '127' }), 400, 'destination_query_invalid');
  await expectError(await search(base, '합성 장소', { origin_lat: '37' }), 400, 'destination_query_invalid');
  await expectError(await search(base, '합성 장소', { limit: '11' }), 400, 'destination_query_invalid');
  await expectError(await fetch(base + SEARCH + '?query=a&query=b'), 400, 'destination_query_invalid');
  await expectError(await fetch(base + '/api/walks'), 404, 'navigation_not_found');
  assert.equal(calls, 0);
});

test('reports missing or oversized credentials and rereads a provisioned key file on each request', async (t) => {
  const directory = await mkdtemp(join(tmpdir(), 'kakao-relay-test-'));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const file = join(directory, 'test-credential.txt');
  const keys = [];
  const base = await listen(t, async (_url, options) => {
    keys.push(options.headers.authorization);
    return Response.json(route());
  }, { WALKSAFE_KAKAO_REST_API_KEY_FILE: file });
  await expectError(await walk(base), 503, 'kakao_rest_api_key_missing');
  await writeFile(file, 'a'.repeat(1025));
  await expectError(await walk(base), 503, 'kakao_rest_api_key_missing');
  assert.deepEqual(keys, []);
  await writeFile(file, `${KEY}\r\n`);
  assert.equal((await (await walk(base)).json()).provider, 'kakao_walk');
  await writeFile(file, 'rotated-test-key');
  assert.equal((await (await walk(base)).json()).provider, 'kakao_walk');
  assert.deepEqual(keys, [`KakaoAK ${KEY}`, 'KakaoAK rotated-test-key']);
});

test('does not follow redirects and returns only normalized upstream errors', async (t) => {
  let upstream, calls = 0;
  const base = await listen(t, async (url, options) => {
    calls++;
    assert.equal(url.hostname, 'dapi.kakao.com');
    assert.equal(options.redirect, 'manual');
    return upstream;
  });
  for (const [status, body, downstream, code] of [
    [302, { raw: USER_VALUE }, 502, 'kakao_provider_error'],
    [401, { raw: USER_VALUE }, 502, 'kakao_upstream_auth_failed'],
    [403, { raw: USER_VALUE }, 502, 'kakao_upstream_auth_failed'],
    [429, { raw: USER_VALUE }, 429, 'kakao_rate_limited'],
    [400, { code: -10, raw: USER_VALUE }, 429, 'kakao_rate_limited'],
    [400, { code: -11, raw: USER_VALUE }, 429, 'kakao_rate_limited'],
    [504, { raw: USER_VALUE }, 504, 'kakao_timeout'],
  ]) {
    upstream = Response.json(body, { status, headers: { location: 'https://untrusted.invalid/' } });
    await expectError(await walk(base), downstream, code);
  }
  assert.equal(calls, 7);
});

test('bounds Kakao response bytes with and without declared length', async (t) => {
  let upstream;
  const base = await listen(t, async () => upstream);
  upstream = new Response('{}', { headers: { 'content-length': String(2 * 1024 * 1024 + 1) } });
  await expectError(await walk(base), 502, 'invalid_kakao_response');
  let cancelled = false;
  upstream = new Response(new ReadableStream({
    start(controller) { controller.enqueue(new Uint8Array(128 * 1024 + 1)); },
    cancel() { cancelled = true; },
  }));
  await expectError(await search(base), 502, 'invalid_kakao_response');
  assert.equal(cancelled, true);
});
