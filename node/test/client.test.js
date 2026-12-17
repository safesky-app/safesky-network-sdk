// The client against local stand ins that verify signatures as the API does.

import assert from 'node:assert/strict';
import dgram from 'node:dgram';
import http from 'node:http';
import { after, afterEach, before, beforeEach, describe, it } from 'node:test';
import { setTimeout as sleep } from 'node:timers/promises';
import { gunzipSync, gzipSync } from 'node:zlib';

import {
  PRODUCTION, RateLimitedError, RefusedError, SafeSkyNetworkClient, TransportError, USER_AGENT,
} from '../src/index.js';
import { encodeBinaryRefusal, encodeBinaryReply } from '../src/codec.js';
import {
  b64url, canonicalRequest, deriveKey, deriveKid, INFO_HTTP, INFO_UDP, signHttp, signUdp,
} from '../src/signing.js';

const KEY = 'ssn_test_unittest0000000000000000000000000000000000';
const OTHER = {
  id: 'SN0123456789', latitude: 50.7, longitude: 4.4, altitude: 600, lastUpdate: 1763200000, groundSpeed: 30,
  course: 90, aircraftType: 'GLIDER', status: 'AIRBORNE', distance: 1500,
};
const OTHER_JSON = {
  id: OTHER.id, latitude: 50.7, longitude: 4.4, altitude: 600, last_update: 1763200000, ground_speed: 30,
  course: 90, aircraft_type: 'GLIDER', status: 'AIRBORNE', distance: 1500,
};
// An advisory as a UDP reply carries it: among the items, told apart by its transponder type, without its area.
const ADVISORY_ITEM = {
  id: 'SA0123456789', latitude: 50.84, longitude: 4.35, altitude: 120, lastUpdate: 1763200000, groundSpeed: 0,
  course: 0, aircraftType: 'UAV', status: 'AIRBORNE', callSign: 'Bridge inspection', transponderType: 'ADVISORY',
  distance: 900,
};
const AREA = { type: 'Polygon', coordinates: [[[4.35, 50.84], [4.36, 50.84], [4.36, 50.85], [4.35, 50.84]]] };
// The same advisory as the HTTPS answer carries it, with its `advisory` object (specification 4.9).
const ADVISORY_JSON = {
  id: 'SA0123456789', latitude: 50.84, longitude: 4.35, altitude: 120, last_update: 1763200000, ground_speed: null,
  course: null, vertical_rate: null, aircraft_type: 'UAV', status: 'AIRBORNE', call_sign: 'Bridge inspection',
  transponder_type: 'ADVISORY', distance: 900,
  advisory: { radius: 450, remarks: 'Inspection of the bridge, 2 drones', area: AREA },
};

function position(id = 'unit-1', extra = {}) {
  return {
    id, latitude: 50.6943, longitude: 4.3907, altitude: 450, groundSpeed: 42, course: 270,
    aircraftType: 'MOTORPLANE', ...extra,
  };
}

/** Verifies SS-HMAC like the server, then answers from the scenario of the test. */
class FakeApi {
  constructor() {
    this.scenario = []; // [status, headers, body or function(json)] answered in turn, the last one repeats
    this.seen = [];
    this.nonces = new Set();
    this.gzipAnswers = false;
    this.server = http.createServer((req, res) => this.handle(req, res));
  }

  async start() {
    await new Promise((resolve) => this.server.listen(0, '127.0.0.1', resolve));
    this.baseUrl = `http://127.0.0.1:${this.server.address().port}`;
  }

  handle(req, res) {
    const chunks = [];
    req.on('data', (c) => chunks.push(c));
    req.on('end', () => {
      const body = Buffer.concat(chunks);
      const url = new URL(req.url, 'http://stand-in');
      const query = url.search.replace(/^\?/, '');
      const h = req.headers;
      const canonical = canonicalRequest(req.method, url.pathname, query, h.host ?? '', h['x-ss-date'] ?? '',
        h['x-ss-nonce'] ?? '', body);
      const expected = signHttp(deriveKey(KEY, INFO_HTTP), canonical);
      const authorization = h.authorization ?? '';
      const ok = authorization.includes(`Signature=${expected}`)
        && authorization.includes(`Credential=${deriveKid(KEY)}/v1`)
        && h['x-ss-alg'] === 'SS-HMAC-SHA256-V1'
        && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$/.test(h['x-ss-date'] ?? '')
        && !this.nonces.has(h['x-ss-nonce']);
      this.nonces.add(h['x-ss-nonce']);
      const gzipped = h['content-encoding'] === 'gzip';
      const decoded = gzipped ? gunzipSync(body) : body;
      this.seen.push({
        method: req.method, path: url.pathname, query, gzip: gzipped, headers: h,
        json: decoded.length ? JSON.parse(decoded.toString('utf8')) : null,
      });
      let status;
      let headers;
      let answer;
      if (url.pathname === '/v1/network/health') {
        [status, headers, answer] = [200, {}, { ok: true, backend: 'stand-in' }];
      } else if (!ok) {
        [status, headers, answer] = [401, {}, { reason: 'signature', field: null, message: 'bad signature' }];
      } else {
        const index = Math.min(this.seen.length - 1, this.scenario.length - 1);
        [status, headers, answer] = this.scenario[index];
        if (typeof answer === 'function') answer = answer(this.seen.at(-1).json);
      }
      let data = Buffer.from(JSON.stringify(answer), 'utf8');
      const out = { ...headers, 'Content-Type': 'application/json' };
      if (this.gzipAnswers && /gzip/.test(h['accept-encoding'] ?? '')) {
        data = gzipSync(data);
        out['Content-Encoding'] = 'gzip';
      }
      out['Content-Length'] = String(data.length);
      res.writeHead(status, out);
      res.end(data);
    });
  }

  stop() {
    this.server.closeAllConnections?.();
    return new Promise((resolve) => this.server.close(resolve));
  }
}

/** Verifies the UDP signature and replies with two datagrams, as the API cuts long replies. */
class FakeUdp {
  constructor() {
    this.socket = dgram.createSocket('udp4');
    this.received = [];
    this.mode = 'reply';
    const udpKey = deriveKey(KEY, INFO_UDP);
    this.socket.on('message', (data, rinfo) => {
      this.received.push(data);
      if (this.mode === 'silent') return;
      const send = (buffer) => this.socket.send(buffer, rinfo.port, rinfo.address);
      if (this.mode === 'late') {
        // Answers after the reply timeout of the client: a late reply that must not count for the next send.
        this.mode = 'reply';
        setTimeout(() => send(encodeBinaryReply(1, 1, [{ ...OTHER, id: 'LATE' }])), 600);
        return;
      }
      if (data.subarray(0, 4).toString('ascii') === 'SSN2') {
        const payload = data.subarray(36);
        const signature = data.subarray(20, 36);
        if (!signUdp(udpKey, payload).equals(signature)) return;
        if (!data.subarray(4, 20).equals(Buffer.from(deriveKid(KEY), 'base64url'))) return;
        if (this.mode === 'refuse') {
          send(encodeBinaryRefusal({ status: 422, reason: 'units', field: 'altitude', message: 'metres' }));
          return;
        }
        if (this.mode === 'advisory') {
          // An advisory among the aircraft, in the second datagram, as the API cuts long replies.
          send(encodeBinaryReply(1, 2, [OTHER]));
          send(encodeBinaryReply(2, 2, [ADVISORY_ITEM, { ...OTHER, id: 'SECOND' }]));
          return;
        }
        // Part 2 first: the library must put the parts back in order.
        send(encodeBinaryReply(2, 2, [{ ...OTHER, id: 'SECOND' }]));
        send(encodeBinaryReply(1, 2, [OTHER]));
      } else {
        const cut = data.indexOf(0x0a);
        const [, kid, signature] = data.subarray(0, cut).toString('ascii').split(' ');
        const payload = data.subarray(cut + 1);
        if (kid !== deriveKid(KEY) || b64url(signUdp(udpKey, payload)) !== signature) return;
        if (this.mode === 'refuse') {
          send(Buffer.from('SSN1 ERR\n{"reason":"units","field":"altitude","message":"metres"}'));
          return;
        }
        const row = [OTHER.id, OTHER.latitude, OTHER.longitude, OTHER.altitude, OTHER.lastUpdate, 30, 90, 1, 'A',
          null, null, null, 1500];
        send(Buffer.from('SSN1 OK 1/1\n' + JSON.stringify([row])));
      }
    });
  }

  async start() {
    await new Promise((resolve) => this.socket.bind(0, '127.0.0.1', resolve));
    this.port = this.socket.address().port;
  }

  stop() {
    return new Promise((resolve) => this.socket.close(resolve));
  }
}

describe('client against local stand ins', () => {
  const api = new FakeApi();
  const udp = new FakeUdp();
  let client;

  before(async () => {
    await api.start();
    await udp.start();
  });

  after(async () => {
    await api.stop();
    await udp.stop();
  });

  beforeEach(() => {
    api.seen = [];
    api.gzipAnswers = false;
    api.scenario = [[200, {}, { accepted: true, traffic: [OTHER_JSON] }]];
    udp.mode = 'reply';
    udp.received = [];
    client = new SafeSkyNetworkClient(KEY, {
      baseUrl: api.baseUrl, udpAddress: { host: '127.0.0.1', port: udp.port }, udpReplyTimeout: 0.5,
      minInterval: 0.2,
    });
  });

  afterEach(async () => {
    await client.close();
  });

  it('picks the addresses from the key prefix', async () => {
    const sandbox = new SafeSkyNetworkClient(KEY);
    assert.equal(sandbox.baseUrl, 'https://sandbox-api.safesky-network.com');
    assert.deepEqual(sandbox.udpAddress, { host: 'sandbox-udp.safesky-network.com', port: 52100 });
    const live = new SafeSkyNetworkClient('ssn_live_x');
    assert.equal(live.baseUrl, PRODUCTION.baseUrl);
    assert.deepEqual(live.udpAddress, { host: 'udp.safesky-network.com', port: 52100 });
    assert.throws(() => new SafeSkyNetworkClient('sk_live_enterprise'), TypeError);
    assert.throws(() => new SafeSkyNetworkClient(undefined), TypeError);
    await sandbox.close();
    await live.close();
  });

  it('never shows the key when the client is logged', () => {
    assert.ok(!JSON.stringify(client).includes(KEY));
    assert.ok(!Object.keys(client).includes('_key'));
  });

  it('signs an HTTPS position and returns the traffic', async () => {
    const result = await client.sendPosition(position(), { transport: 'https', radius: 5000 });
    assert.equal(result.accepted, true);
    assert.equal(result.transport, 'https');
    assert.equal(result.traffic[0].id, 'SN0123456789');
    assert.equal(result.traffic[0].groundSpeed, 30);
    assert.equal(result.traffic[0].verticalRate, null);
    const seen = api.seen[0];
    assert.equal(seen.query, 'radius=5000');
    assert.equal(seen.json.aircraft_type, 'MOTORPLANE');
    assert.equal(seen.json.ground_speed, 42);
    assert.equal(seen.json.status, 'AIRBORNE');
    assert.ok(Number.isInteger(seen.json.last_update));
    assert.equal(seen.headers['user-agent'], USER_AGENT);
    assert.equal(seen.headers['user-agent'], 'safesky-network-node/0.3.0');
    assert.equal(seen.headers['accept-encoding'], 'gzip');
    assert.equal(seen.headers.host, new URL(api.baseUrl).host);
  });

  it('raises a refusal with its reason and does not retry it', async () => {
    api.scenario = [[422, {}, { reason: 'units', field: 'altitude', message: 'metres AMSL' }]];
    await assert.rejects(client.sendPosition(position(), { transport: 'https' }), (error) => {
      assert.ok(error instanceof RefusedError);
      assert.equal(error.reason, 'units');
      assert.equal(error.status, 422);
      assert.equal(error.field, 'altitude');
      assert.equal(error.refusal.message, 'metres AMSL');
      return true;
    });
    assert.equal(api.seen.length, 1);
  });

  it('waits as asked after a 429, then succeeds with a new nonce', async () => {
    api.scenario = [
      [429, { 'Retry-After': '1' }, { reason: 'rate', field: null, message: 'slow down' }],
      [200, {}, { traffic: [], limits: { max_radius: 50000 } }],
    ];
    const started = performance.now();
    const result = await client.getTraffic(50.69, 4.39, 3000);
    assert.ok(performance.now() - started >= 1000);
    assert.equal(api.seen.length, 2);
    assert.notEqual(api.seen[0].headers['x-ss-nonce'], api.seen[1].headers['x-ss-nonce']);
    assert.equal(api.seen[1].query, 'lat=50.69&lng=4.39&radius=3000');
    assert.equal(result.limits.max_radius, 50000);
  });

  it('raises rate limited when the 429 persists', async () => {
    api.scenario = [[429, { 'Retry-After': '0' }, { reason: 'rate', field: null, message: 'slow down' }]];
    await assert.rejects(client.getTraffic(50.69, 4.39), (error) => {
      assert.ok(error instanceof RateLimitedError);
      assert.ok(error instanceof RefusedError);
      assert.equal(error.retryAfter, 0);
      assert.equal(error.reason, 'rate');
      return true;
    });
    assert.equal(api.seen.length, client.maxRetries + 1);
  });

  it('retries a 503, then raises a transport error when it persists', async () => {
    api.scenario = [[503, {}, {}], [200, {}, { traffic: [], limits: {} }]];
    const one = new SafeSkyNetworkClient(KEY, { baseUrl: api.baseUrl, maxRetries: 1 });
    try {
      await one.getTraffic(50.69, 4.39);
      assert.equal(api.seen.length, 2);
      api.seen = [];
      api.scenario = [[504, {}, {}]];
      await assert.rejects(one.getTraffic(50.69, 4.39), (error) => {
        assert.ok(error instanceof TransportError);
        assert.equal(error.status, 504);
        return true;
      });
      assert.equal(api.seen.length, 2);
    } finally {
      await one.close();
    }
  });

  it('raises a transport error when nothing answers', async () => {
    const gone = new SafeSkyNetworkClient(KEY, { baseUrl: 'http://127.0.0.1:1', maxRetries: 0 });
    await assert.rejects(gone.getTraffic(50.69, 4.39), TransportError);
    await gone.close();
  });

  it('lists the advisories of an HTTPS answer apart, with their area', async () => {
    api.scenario = [
      [200, {}, { accepted: true, traffic: [OTHER_JSON], advisories: [ADVISORY_JSON] }],
      [200, {}, { traffic: [OTHER_JSON], advisories: [ADVISORY_JSON], limits: {} }],
    ];
    const result = await client.sendPosition(position(), { transport: 'https' });
    assert.deepEqual(result.traffic.map((t) => t.id), ['SN0123456789']);
    assert.equal(result.traffic[0].advisory, null);
    assert.deepEqual(result.advisories.map((a) => a.id), ['SA0123456789']);
    const advisory = result.advisories[0];
    assert.equal(advisory.transponderType, 'ADVISORY');
    assert.equal(advisory.aircraftType, 'UAV');
    assert.equal(advisory.groundSpeed, null);
    assert.deepEqual(advisory.advisory, { radius: 450, remarks: 'Inspection of the bridge, 2 drones', area: AREA });
    const traffic = await client.getTraffic(50.69, 4.39, 3000);
    assert.deepEqual(traffic.traffic.map((t) => t.id), ['SN0123456789']);
    assert.equal(traffic.advisories[0].advisory.radius, 450);
  });

  it('gives the same shape when an older server mixes advisories into the traffic', async () => {
    const mixed = { ...ADVISORY_JSON, transponder_type: 'Advisory' }; // the type is compared whatever its case
    api.scenario = [
      [200, {}, { accepted: true, traffic: [mixed, OTHER_JSON] }],
      [200, {}, { traffic: [OTHER_JSON, mixed], limits: {} }],
    ];
    const result = await client.sendPosition(position(), { transport: 'https' });
    assert.deepEqual(result.traffic.map((t) => t.id), ['SN0123456789']);
    assert.deepEqual(result.advisories.map((a) => a.id), ['SA0123456789']);
    assert.equal(result.advisories[0].advisory.radius, 450);
    const traffic = await client.getTraffic(50.69, 4.39, 3000);
    assert.deepEqual(traffic.traffic.map((t) => t.id), ['SN0123456789']);
    assert.deepEqual(traffic.advisories.map((a) => a.id), ['SA0123456789']);
    assert.equal(traffic.advisories[0].advisory.remarks, 'Inspection of the bridge, 2 drones');
  });

  it('queries a box', async () => {
    api.scenario = [[200, {}, { traffic: [], limits: {} }]];
    await client.getTrafficInBox(50.6, 4.3, 50.9, 4.6, { altitudeMax: 3000 });
    assert.equal(api.seen[0].query, 'bbox=4.3,50.6,4.6,50.9&altitude_max=3000');
  });

  it('keeps your own ids out of a traffic query', async () => {
    api.scenario = [[200, {}, { traffic: [], limits: {} }], [200, {}, { traffic: [], limits: {} }]];
    await client.getTraffic(50.69, 4.39, 3000, { ids: ['OO-ABC'] });
    assert.equal(api.seen[0].query, 'lat=50.69&lng=4.39&radius=3000&id=OO-ABC');
    await client.getTrafficInBox(50.6, 4.3, 50.9, 4.6, { ids: ['OO-ABC', 'OO-DEF'] });
    assert.equal(api.seen[1].query, 'bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF');
    const tooMany = Array.from({ length: 51 }, (_, i) => `A${i}`);
    await assert.rejects(client.getTraffic(50.69, 4.39, undefined, { ids: tooMany }), TypeError);
    await assert.rejects(client.getTraffic(50.69, 4.39, undefined, { ids: ['has,comma'] }), TypeError);
    assert.equal(api.seen.length, 2);
  });

  it('gzips a large batch and splits it by 500, with indexes rebased', async () => {
    const answer = (body) => ({
      accepted: true, accepted_count: body.length - 1,
      refused: [{ index: 0, id: body[0].id, reason: 'cadence', field: null, message: '' }],
    });
    api.scenario = [[200, {}, answer]];
    const positions = Array.from({ length: 620 }, (_, i) => position(`fleet-${i}`));
    const result = await client.sendPositions(positions);
    assert.deepEqual(api.seen.map((s) => s.json.length), [500, 120]);
    assert.ok(api.seen.every((s) => s.gzip));
    assert.equal(result.acceptedCount, 618);
    assert.deepEqual(result.refused.map((r) => r.index), [0, 500]);
    assert.deepEqual(result.refused.map((r) => r.id), ['fleet-0', 'fleet-500']);
  });

  it('decompresses a gzipped answer', async () => {
    api.gzipAnswers = true;
    api.scenario = [[200, {}, { traffic: [OTHER_JSON], limits: { max_aircraft: 300 } }]];
    const result = await client.getTraffic(50.69, 4.39);
    assert.equal(result.traffic[0].id, 'SN0123456789');
    assert.equal(result.limits.max_aircraft, 300);
  });

  it('reads the health answer without a signature', async () => {
    const health = await client.health();
    assert.equal(health.ok, true);
    assert.equal(api.seen[0].headers.authorization, undefined);
  });

  it('collects every reply datagram over binary UDP, in order', async () => {
    const result = await client.sendPosition(position());
    assert.equal(result.accepted, true);
    assert.equal(result.transport, 'udp');
    assert.deepEqual(result.traffic.map((t) => t.id), ['SN0123456789', 'SECOND']);
    assert.equal(udp.received[0].subarray(0, 4).toString('ascii'), 'SSN2');
    assert.equal(result.traffic[0].distance, 1500);
    assert.equal(result.traffic[0].aircraftType, 'GLIDER');
  });

  it('speaks the text layout', async () => {
    const text = new SafeSkyNetworkClient(KEY, {
      udpLayout: 'text', udpAddress: { host: '127.0.0.1', port: udp.port }, udpReplyTimeout: 0.5,
    });
    try {
      const result = await text.sendPosition(position('text-1'));
      assert.equal(result.accepted, true);
      assert.equal(result.traffic[0].aircraftType, 'GLIDER');
      assert.equal(result.traffic[0].distance, 1500);
      assert.ok(udp.received[0].toString('ascii').startsWith('SSN1 '));
    } finally {
      await text.close();
    }
  });

  it('lists the advisories of a UDP reply apart, and replays them for a skipped position', async () => {
    udp.mode = 'advisory';
    const result = await client.sendPosition(position('adv-1'));
    assert.equal(result.accepted, true);
    assert.deepEqual(result.traffic.map((t) => t.id), ['SN0123456789', 'SECOND']);
    assert.deepEqual(result.advisories.map((a) => a.id), ['SA0123456789']);
    assert.equal(result.advisories[0].transponderType, 'ADVISORY');
    assert.equal(result.advisories[0].advisory, null); // the datagram carries no area
    assert.equal(result.advisories[0].distance, 900);
    const again = await client.sendPosition(position('adv-1'));
    assert.equal(again.skipped, true);
    assert.deepEqual(again.traffic, result.traffic);
    assert.deepEqual(again.advisories, result.advisories);
  });

  it('treats UDP silence as no answer, not an error', async () => {
    udp.mode = 'silent';
    const started = performance.now();
    const result = await client.sendPosition(position('quiet-1'));
    assert.equal(result.accepted, null);
    assert.deepEqual(result.traffic, []);
    assert.ok(performance.now() - started >= 450);
  });

  it('drops a late reply to an earlier datagram', async () => {
    udp.mode = 'late';
    assert.equal((await client.sendPosition(position('late-1'))).accepted, null);
    await sleep(200); // the late reply arrives between the two sends
    const result = await client.sendPosition(position('late-2'));
    assert.deepEqual(result.traffic.map((t) => t.id), ['SN0123456789', 'SECOND']);
  });

  it('raises a UDP refusal, in both layouts', async () => {
    udp.mode = 'refuse';
    await assert.rejects(client.sendPosition(position('refused-1')), (error) => {
      assert.ok(error instanceof RefusedError);
      assert.equal(error.reason, 'units');
      assert.equal(error.status, 422);
      assert.equal(error.field, 'altitude');
      return true;
    });
    const text = new SafeSkyNetworkClient(KEY, {
      udpLayout: 'text', udpAddress: { host: '127.0.0.1', port: udp.port }, udpReplyTimeout: 0.5,
    });
    try {
      await assert.rejects(text.sendPosition(position('refused-2')), (error) => {
        assert.equal(error.reason, 'units');
        assert.equal(error.status, 400);
        return true;
      });
    } finally {
      await text.close();
    }
  });

  it('does not send positions faster than the cadence', async () => {
    const first = await client.sendPosition(position('fast-1'));
    const second = await client.sendPosition(position('fast-1'));
    assert.equal(first.skipped, false);
    assert.equal(second.skipped, true);
    assert.equal(second.accepted, null);
    assert.deepEqual(second.traffic, first.traffic);
    assert.equal(udp.received.length, 1);
    await sleep(1050); // lastUpdate must move on by a second as well
    assert.equal((await client.sendPosition(position('fast-1'))).skipped, false);
    assert.equal(udp.received.length, 2);
  });

  it('serialises concurrent UDP sends', async () => {
    const results = await Promise.all([1, 2, 3].map((i) => client.sendPosition(position(`many-${i}`))));
    assert.ok(results.every((r) => r.accepted === true && r.traffic.length === 2));
    assert.equal(udp.received.length, 3);
  });

  it('catches the types the API refuses before sending', async () => {
    for (const kind of ['MILITARY', 'STATIC_OBJECT', 'SLACKLINE']) {
      await assert.rejects(client.sendPosition(position('typed-1', { aircraftType: kind })), TypeError);
    }
    assert.deepEqual(udp.received, []);
    assert.deepEqual(api.seen, []);
    // A drone sends its position like any other aircraft (specification 4.4).
    assert.equal((await client.sendPosition(position('drone-1', { aircraftType: 'UAV' }))).accepted, true);
    assert.equal(udp.received.length, 1);
  });

  it('checks the rest of the position before sending', async () => {
    const bad = [
      position('has space'), position(''), position('x'.repeat(21)), position('ok', { latitude: 91 }),
      position('ok', { longitude: Number.NaN }), position('ok', { status: 'FLYING' }),
      position('ok', { rfIds: ['a', 'b', 'c', 'd'] }), position('ok', { callSign: 'é' }),
      position('ok', { altitude: undefined }),
    ];
    for (const p of bad) await assert.rejects(client.sendPosition(p), TypeError);
    await assert.rejects(client.sendPositions([position('ok'), position('bad id')]), TypeError);
    assert.deepEqual(udp.received, []);
    assert.deepEqual(api.seen, []);
  });

  it('leaves the position given unchanged', async () => {
    const p = position('mine-1');
    await client.sendPosition(p, { transport: 'https' });
    assert.equal(p.lastUpdate, undefined);
    assert.equal(p.status, undefined);
  });
});
