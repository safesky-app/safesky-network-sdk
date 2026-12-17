// The SafeSky Network API client (API specification 4.7 and 4.8).
//
// Two calls cover most integrations:
//
// * sendPosition sends the position of one aircraft and returns the traffic around it, over UDP (binary by
//   default) or HTTPS;
// * getTraffic returns the traffic around a point, over HTTPS.
//
// Signing, retries, waiting when the API asks for it, reassembly of UDP replies, the one second cadence per
// aircraft and the supervision of the UDP link in flight are handled here, so an integration built on this client
// behaves as the technical check expects and keeps working on an unstable cellular link.

import { randomUUID } from 'node:crypto';
import http from 'node:http';
import https from 'node:https';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleepMs } from 'node:timers/promises';
import { debuglog } from 'node:util';
import { gunzipSync, gzipSync } from 'node:zlib';

import { binaryDatagram, decodeReply, textDatagram } from './codec.js';
import { RateLimitedError, RefusedError, SafeSkyNetworkError, TransportError } from './errors.js';
import { DatagramTransport, LinkSupervisor, linkSupervisionOptions, UdpTransportFailure } from './link.js';
import { positionToJson, splitAdvisories, stamp, trafficItemFromJson, validatePosition } from './models.js';
import {
  ALGORITHM, authorizationHeader, canonicalRequest, deriveKey, deriveKid, INFO_HTTP, signHttp,
} from './signing.js';

const log = debuglog('safesky-network');

export const VERSION = '0.3.1';

/** Addresses per kind of key (specification 8.2 and 8.3). The prefix of the key picks one. */
export const SANDBOX = Object.freeze({
  baseUrl: 'https://sandbox-api.safesky-network.com',
  udpAddress: Object.freeze({ host: 'sandbox-udp.safesky-network.com', port: 52100 }),
});
export const PRODUCTION = Object.freeze({
  baseUrl: 'https://api.safesky-network.com',
  udpAddress: Object.freeze({ host: 'udp.safesky-network.com', port: 52100 }),
});

export const MAX_BATCH = 500;
/** Ids one traffic query may leave out (API: GET /v1/traffic, `id`). */
export const MAX_TRAFFIC_IDS = 50;
export const GZIP_ABOVE_BYTES = 1024;
export const USER_AGENT = `safesky-network-node/${VERSION}`;

// Errors of the TLS layer that mean the certificate chain could not be checked. Retrying never helps.
const CERTIFICATE_ERRORS = new Set([
  'UNABLE_TO_GET_ISSUER_CERT', 'UNABLE_TO_GET_ISSUER_CERT_LOCALLY', 'UNABLE_TO_VERIFY_LEAF_SIGNATURE',
  'SELF_SIGNED_CERT_IN_CHAIN', 'DEPTH_ZERO_SELF_SIGNED_CERT', 'CERT_HAS_EXPIRED', 'CERT_NOT_YET_VALID',
  'CERT_UNTRUSTED', 'CERT_SIGNATURE_FAILURE', 'CERT_REVOKED', 'ERR_TLS_CERT_ALTNAME_INVALID',
]);

const monotonic = () => performance.now() / 1000;
const sleep = (seconds) => sleepMs(Math.max(0, seconds) * 1000);
const given = (x) => x !== undefined && x !== null;

/** The X-SS-Date format: ISO 8601 UTC with milliseconds, for example 2026-11-15T12:00:00.000Z. */
export function nowIso() {
  return new Date().toISOString();
}

/** One query value, escaped as the reference library does (letters, digits and `_.-~,` kept). */
function escape(value) {
  return encodeURIComponent(String(value))
    .replace(/[!'()*]/g, (c) => '%' + c.charCodeAt(0).toString(16).toUpperCase())
    .replace(/%2C/g, ',');
}

/** The query string of the parameters that are given, in the order given. */
export function buildQuery(params) {
  return Object.entries(params)
    .filter(([, value]) => given(value))
    .map(([name, value]) => `${name}=${escape(value)}`)
    .join('&');
}

// 1 to 20 printable ASCII characters (0x21 to 0x7E) without a comma, which separates the ids in the query.
const TRAFFIC_ID = /^[\x21-\x2B\x2D-\x7E]{1,20}$/;

/** The `id` query value: your own aircraft's ids joined with commas, or undefined when there are none. */
function trafficIds(ids) {
  if (!given(ids)) return undefined;
  const values = Array.from(ids);
  if (values.length === 0) return undefined;
  if (values.length > MAX_TRAFFIC_IDS) {
    throw new TypeError(`ids: at most ${MAX_TRAFFIC_IDS} ids in one traffic query`);
  }
  for (const one of values) {
    if (typeof one !== 'string' || !TRAFFIC_ID.test(one)) {
      throw new TypeError('ids: each id is 1 to 20 printable ASCII characters without spaces or commas');
    }
  }
  return values.join(',');
}

/**
 * The aircraft and the advisories of an HTTPS answer. The API lists the advisories in `advisories`; an older
 * server lists them among the aircraft, so `traffic` is split by transponder type whatever the shape, and the app
 * sees one shape.
 */
function trafficAndAdvisories(answer) {
  const { traffic, advisories: misplaced } = splitAdvisories((answer.traffic ?? []).map(trafficItemFromJson));
  return { traffic, advisories: [...(answer.advisories ?? []).map(trafficItemFromJson), ...misplaced] };
}

/** 1, 2, 4 seconds and so on, with jitter so that many devices do not retry together. */
export function backoff(attempt) {
  return Math.min(2 ** attempt, 30) * (0.5 + Math.random() / 2);
}

function retryAfterSeconds(value) {
  if (value === undefined || value === null || String(value).trim() === '') return null;
  const n = Number(value);
  return Number.isFinite(n) ? Math.min(Math.max(n, 0), 300) : null;
}

function isCertificateError(error) {
  return CERTIFICATE_ERRORS.has(error?.code);
}

function transportError(what, error) {
  if (isCertificateError(error)) {
    return new TransportError(`${what}: the certificate of the API could not be verified (${error.code}). `
      + 'A proxy or antivirus that inspects TLS is the usual cause: give Node its root certificate with '
      + 'NODE_EXTRA_CA_CERTS=/path/to/root.pem, or run Node 22 or later with --use-system-ca to trust the '
      + 'certificates of the operating system. Never turn certificate checks off.', { cause: error });
  }
  return new TransportError(`${what}: ${error?.message ?? error}`, { cause: error });
}

function parseJson(response, tolerate) {
  let data = response.body;
  try {
    if (/gzip/i.test(response.headers['content-encoding'] ?? '')) data = gunzipSync(data);
    return data.length ? JSON.parse(data.toString('utf8')) : {};
  } catch (error) {
    if (tolerate) return {};
    throw new SafeSkyNetworkError(`the API answered ${response.status} with a body that is not JSON`,
      { cause: error });
  }
}

/** A client for one API key. */
export class SafeSkyNetworkClient {
  /**
   * @param {string} apiKey the key from the SafeSky Network Developer Portal, `ssn_test_` (sandbox) or `ssn_live_`
   *   (production). The prefix picks the addresses.
   * @param {object} [options] transport, udpLayout, baseUrl, udpAddress, timeout, udpReplyTimeout, maxRetries,
   *   minInterval (times in seconds), linkSupervision (the parameters of specification 4.8).
   */
  constructor(apiKey, options = {}) {
    if (typeof apiKey !== 'string' || !(apiKey.startsWith('ssn_test_') || apiKey.startsWith('ssn_live_'))) {
      throw new TypeError('apiKey: a SafeSky Network API key starts with ssn_test_ or ssn_live_');
    }
    const {
      transport = 'udp', udpLayout = 'binary', baseUrl, udpAddress, timeout = 10.0, udpReplyTimeout = 1.5,
      maxRetries = 3, minInterval = 1.0, linkSupervision = {},
    } = options;
    if (transport !== 'udp' && transport !== 'https') throw new TypeError('transport: udp or https');
    if (udpLayout !== 'binary' && udpLayout !== 'text') throw new TypeError('udpLayout: binary or text');
    const addresses = apiKey.startsWith('ssn_test_') ? SANDBOX : PRODUCTION;
    // The key is kept out of enumeration and inspection, so that logging the client never prints it.
    Object.defineProperty(this, '_key', { value: apiKey, enumerable: false });
    Object.defineProperty(this, '_httpKey', { value: deriveKey(apiKey, INFO_HTTP), enumerable: false });
    this.kid = deriveKid(apiKey);
    this.baseUrl = (baseUrl ?? addresses.baseUrl).replace(/\/+$/, '');
    const url = new URL(this.baseUrl);
    if (url.protocol !== 'https:' && url.protocol !== 'http:') throw new TypeError('baseUrl: an http or https URL');
    this._url = url;
    this._basePath = url.pathname.replace(/\/+$/, '');
    this._lib = url.protocol === 'https:' ? https : http;
    this._agent = null;
    const udp = udpAddress ?? addresses.udpAddress;
    if (!udp || typeof udp.host !== 'string' || !Number.isInteger(udp.port)) {
      throw new TypeError('udpAddress: { host, port }');
    }
    this.udpAddress = { host: udp.host, port: udp.port };
    this.transport = transport;
    this.udpLayout = udpLayout;
    this.timeout = timeout;
    this.udpReplyTimeout = udpReplyTimeout;
    this.maxRetries = maxRetries;
    this.minInterval = minInterval;
    this.linkSupervision = linkSupervisionOptions(linkSupervision);
    this._lastSent = new Map();
    this._udp = null;
    this._udpQueue = Promise.resolve();
    this._waiting = new Map();
    this._tickets = 0;
    this._link = new LinkSupervisor(this.linkSupervision);
    this._observer = {};
    // Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
    this._now = monotonic;
    this._transportFactory = (address) => new DatagramTransport(address);
    this._jitter = (upTo) => (upTo > 0 ? Math.random() * upTo : 0);
  }

  // ------------------------------------------------------------ the link

  /** The UDP link as the client sees it from the replies of the API (specification 4.8). */
  get linkStatus() {
    return this._link.status(this._now());
  }

  /**
   * Registers what the app wants to hear: `stateChanged(state)` on every change of the link state, and
   * `warning(message)` for the rate limited offline warnings. Replaces the previous observer.
   */
  setLinkObserver(observer = {}) {
    this._observer = observer ?? {};
  }

  /**
   * Tells the client that the network changed (a new interface, a new address): the next send rebinds the
   * socket first, whatever the backoff. Ignored during the startup grace.
   *
   * `network` identifies the network your platform reported (its handle, its name or its transport, for example
   * `'100:cellular'`): the same network reported again is then ignored, so a platform that repeats its signal
   * never rebinds a working socket. Without it every call counts.
   */
  notifyNetworkChanged(network) {
    this._link.noteNetworkChanged(this._now(), network ?? null);
  }

  /** The shared link scenarios inject the clock, the transport and the jitter here. Tests only. */
  _useTestHooks({ clock, transportFactory, jitter }) {
    this._now = clock;
    this._transportFactory = transportFactory;
    this._jitter = jitter;
  }

  // ------------------------------------------------------------ public calls

  /**
   * Sends one position and returns the traffic around it.
   *
   * Over UDP, no answer is not an error: `accepted` is then null, `link` says how the link is doing, and the
   * next position simply follows. A refusal raises RefusedError. `radius` and `altitudeDelta` (metres) tune the
   * traffic returned over HTTPS.
   */
  async sendPosition(position, options = {}) {
    const p = stamp(position);
    validatePosition(p);
    const transport = options.transport ?? this.transport;
    if (transport !== 'udp' && transport !== 'https') throw new TypeError('transport: udp or https');
    const skipped = this._skip(p);
    if (skipped !== null) {
      return {
        accepted: null, traffic: skipped.traffic, advisories: skipped.advisories, transport, skipped: true,
        link: transport === 'udp' ? this.linkStatus : null,
      };
    }
    let result;
    if (transport === 'udp') {
      result = await this._sendUdp(p);
    } else {
      const query = buildQuery({ radius: options.radius, altitude_delta: options.altitudeDelta });
      const answer = await this._request('POST', '/v1/positions', query, positionToJson(p));
      const { traffic, advisories } = trafficAndAdvisories(answer);
      result = {
        accepted: Boolean(answer.accepted), traffic, advisories, transport: 'https', skipped: false, link: null,
      };
    }
    if (!result.skipped) {
      this._lastSent.set(p.id, {
        sentAt: this._now(), lastUpdate: p.lastUpdate, traffic: result.traffic, advisories: result.advisories,
      });
    }
    return result;
  }

  /**
   * Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500. One
   * refused position never fails the others: it is listed in `refused` with its index in your list.
   */
  async sendPositions(positions) {
    const stamped = [...positions].map(stamp);
    stamped.forEach(validatePosition);
    let acceptedCount = 0;
    const refused = [];
    for (let start = 0; start < stamped.length; start += MAX_BATCH) {
      const chunk = stamped.slice(start, start + MAX_BATCH);
      const answer = await this._request('POST', '/v1/positions', '', chunk.map(positionToJson));
      acceptedCount += Number.parseInt(answer.accepted_count ?? 0, 10) || 0;
      for (const r of answer.refused ?? []) {
        refused.push({ ...r, index: start + (Number.parseInt(r.index ?? 0, 10) || 0) });
      }
    }
    return { acceptedCount, refused };
  }

  /**
   * The traffic around a point, `radius` in metres (the API applies its default and maximum).
   *
   * `options.ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at
   * most): they stay out of the answer, as in the reply to a position.
   */
  async getTraffic(latitude, longitude, radius, options = {}) {
    return this._traffic(buildQuery({
      lat: latitude, lng: longitude, radius, altitude_min: options.altitudeMin, altitude_max: options.altitudeMax,
      id: trafficIds(options.ids),
    }));
  }

  /** The traffic in a bounding box (of any size); `options.ids` as in `getTraffic`. */
  async getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, options = {}) {
    const bbox = `${minLongitude},${minLatitude},${maxLongitude},${maxLatitude}`;
    return this._traffic(buildQuery({
      bbox, altitude_min: options.altitudeMin, altitude_max: options.altitudeMax, id: trafficIds(options.ids),
    }));
  }

  /** The API's public health answer. Needs no signature. */
  async health() {
    const path = this._basePath + '/v1/network/health';
    let response;
    try {
      response = await this._send('GET', path, {
        Accept: 'application/json', 'Accept-Encoding': 'gzip', 'User-Agent': USER_AGENT,
      }, null);
    } catch (error) {
      throw transportError('GET /v1/network/health', error);
    }
    if (response.status >= 200 && response.status < 300) return parseJson(response, false);
    const answer = parseJson(response, true);
    throw new RefusedError({
      status: response.status, reason: answer.reason ?? `http_${response.status}`, field: answer.field ?? null,
      message: answer.message ?? response.statusMessage ?? '',
    });
  }

  /** Closes the UDP socket and the HTTPS connections. The client may still be used afterwards. */
  async close() {
    if (this._agent !== null) {
      this._agent.destroy();
      this._agent = null;
    }
    const transport = this._udp;
    this._udp = null;
    if (transport !== null) transport.close();
  }

  // ------------------------------------------------------------ cadence

  /**
   * The last traffic and advisories when this position must not be sent: same aircraft less than `minInterval`
   * ago, or a fix that is not newer than the last one sent (the API would drop both). Null when it may be sent.
   */
  _skip(p) {
    const last = this._lastSent.get(p.id);
    if (last === undefined) return null;
    if (this._now() - last.sentAt < this.minInterval || p.lastUpdate <= last.lastUpdate) {
      log('position of %s not sent: less than %ss after the previous one', p.id, this.minInterval);
      return { traffic: last.traffic, advisories: last.advisories };
    }
    return null;
  }

  // ------------------------------------------------------------ HTTPS

  async _traffic(query) {
    const answer = await this._request('GET', '/v1/traffic', query, null);
    return { ...trafficAndAdvisories(answer), limits: answer.limits ?? {} };
  }

  async _request(method, path, query, body) {
    let raw = body === null || body === undefined ? Buffer.alloc(0) : Buffer.from(JSON.stringify(body), 'utf8');
    const gzipped = raw.length > GZIP_ABOVE_BYTES;
    if (gzipped) raw = gzipSync(raw);
    const fullPath = this._basePath + path;
    const target = fullPath + (query ? '?' + query : '');
    for (let attempt = 0; ; attempt++) {
      // A new date and nonce for every attempt: a nonce is accepted once.
      const date = nowIso();
      const nonce = randomUUID();
      const canonical = canonicalRequest(method, fullPath, query, this._url.host, date, nonce, raw);
      const headers = {
        Authorization: authorizationHeader(this.kid, signHttp(this._httpKey, canonical)),
        'X-SS-Date': date,
        'X-SS-Nonce': nonce,
        'X-SS-Alg': ALGORITHM,
        Accept: 'application/json',
        'Accept-Encoding': 'gzip',
        'User-Agent': USER_AGENT,
      };
      if (body !== null && body !== undefined) headers['Content-Type'] = 'application/json';
      if (gzipped) headers['Content-Encoding'] = 'gzip';
      let response;
      try {
        response = await this._send(method, target, headers, method === 'POST' ? raw : null);
      } catch (error) {
        if (isCertificateError(error) || attempt >= this.maxRetries) {
          throw transportError(`${method} ${path}`, error); // a certificate error: retrying will not help
        }
        log('%s %s failed (%s), retrying', method, path, error.message);
        await sleep(backoff(attempt));
        continue;
      }
      const { status } = response;
      if (status >= 200 && status < 300) return parseJson(response, false);
      const answer = parseJson(response, true);
      const refusal = {
        status,
        reason: answer.reason ?? `http_${status}`,
        field: answer.field ?? null,
        message: answer.message ?? response.statusMessage ?? '',
      };
      if (status === 429) {
        const retryAfter = retryAfterSeconds(response.headers['retry-after']);
        if (attempt >= this.maxRetries) throw new RateLimitedError(refusal, retryAfter);
        const wait = retryAfter ?? backoff(attempt);
        log('rate limited (%s), waiting %ss as asked', refusal.reason, wait.toFixed(1));
        await sleep(wait);
      } else if (status === 502 || status === 503 || status === 504) {
        if (attempt >= this.maxRetries) {
          throw new TransportError(`${method} ${path}: the API answered ${status} after ${attempt + 1} attempts`,
            { status });
        }
        await sleep(backoff(attempt));
      } else {
        // Other refusals are final: retrying the same message would be refused again.
        throw new RefusedError(refusal);
      }
    }
  }

  _agentFor() {
    if (this._agent === null) this._agent = new this._lib.Agent({ keepAlive: true });
    return this._agent;
  }

  /** One HTTP exchange. Resolves with `{ status, statusMessage, headers, body }`; rejects on network errors. */
  _send(method, target, headers, body) {
    const url = this._url;
    return new Promise((resolve, reject) => {
      const allHeaders = { ...headers, Host: url.host };
      if (body !== null) allHeaders['Content-Length'] = String(body.length);
      const request = this._lib.request({
        protocol: url.protocol,
        hostname: url.hostname.replace(/^\[|\]$/g, ''),
        port: url.port || undefined,
        method,
        path: target,
        headers: allHeaders,
        agent: this._agentFor(),
      }, (response) => {
        const chunks = [];
        response.on('data', (chunk) => chunks.push(chunk));
        response.on('error', reject);
        response.on('end', () => resolve({
          status: response.statusCode,
          statusMessage: response.statusMessage,
          headers: response.headers,
          body: Buffer.concat(chunks),
        }));
      });
      request.setTimeout(this.timeout * 1000, () => {
        request.destroy(new Error(`no answer within ${this.timeout} s`));
      });
      request.on('error', reject);
      request.end(body ?? undefined);
    });
  }

  // ------------------------------------------------------------ UDP

  /** Runs `task` after the UDP sends already queued: one send at a time. */
  _serial(task) {
    const run = this._udpQueue.then(task);
    this._udpQueue = run.catch(() => {});
    return run;
  }

  /**
   * One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
   * aircraft replaces it (the older resolves with `skipped`), so positions never pile up behind a slow link.
   */
  _sendUdp(p) {
    const datagram = this.udpLayout === 'binary' ? binaryDatagram(this._key, p) : textDatagram(this._key, p);
    const ticket = ++this._tickets;
    this._waiting.set(p.id, ticket);
    return this._serial(async () => {
      if (this._waiting.get(p.id) !== ticket) {
        const last = this._lastSent.get(p.id);
        return {
          accepted: null, traffic: last?.traffic ?? [], advisories: last?.advisories ?? [], transport: 'udp',
          skipped: true, link: this.linkStatus,
        };
      }
      this._waiting.delete(p.id);
      this._link.noteSend(this._now());
      // A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
      if (this._link.rebindDue(this._now()) && !(await this._rebind())) return this._unanswered();
      const transport = await this._openIfNeeded();
      if (transport === null) return this._unanswered();
      try {
        transport.drain();
        await transport.send(datagram);
      } catch (error) {
        const failure = UdpTransportFailure.classify(error);
        if (failure.isOffline) {
          this._warn(failure.message);
          return this._unanswered();
        }
        if (failure.isDeadSocket) {
          // The socket itself is gone (the system closed it): a fresh one at once, outside the backoff. This
          // send counts as unanswered; the next one goes out on the new socket.
          this._warn(failure.message);
          await this._replaceTransport();
          return this._unanswered(false);
        }
        throw new TransportError(`UDP ${this.udpAddress.host}:${this.udpAddress.port}: ${failure.message}`,
          { cause: error });
      }
      const replies = new Map();
      let total = null;
      const deadline = this._now() + this.udpReplyTimeout;
      while (total === null || replies.size < total) {
        const remaining = deadline - this._now();
        if (remaining <= 0) break;
        const data = await transport.next(remaining);
        if (data === null) break;
        let reply;
        try {
          reply = decodeReply(data);
        } catch {
          log('ignored a datagram that is not a reply');
          continue;
        }
        if (reply.refusal !== null) {
          // A refusal is a reply: the link works. A revoked key is told apart for the app.
          this._changed(this._link.noteReply(this._now(), reply.refusal.reason === 'key_revoked'));
          throw new RefusedError(reply.refusal);
        }
        replies.set(reply.index, reply);
        total = reply.total;
      }
      if (replies.size === 0) return this._unanswered();
      this._changed(this._link.noteReply(this._now()));
      // The datagrams carry the advisories among the aircraft: the app sees them apart, as over HTTPS.
      const items = [...replies.keys()].sort((a, b) => a - b).flatMap((i) => replies.get(i).items);
      const { traffic, advisories } = splitAdvisories(items);
      return { accepted: true, traffic, advisories, transport: 'udp', skipped: false, link: this.linkStatus };
    });
  }

  /**
   * The outcome of a send that got no reply: counted, never an error. When this unanswered send is the one that
   * makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so the next
   * position goes out on a fresh one without waiting for another send.
   */
  async _unanswered(recover = true) {
    this._changed(this._link.noteUnanswered(this._now()));
    if (recover && this._link.rebindDue(this._now())) await this._rebind();
    return { accepted: null, traffic: [], advisories: [], transport: 'udp', skipped: false, link: this.linkStatus };
  }

  /** A rebind decided by the supervisor: counted for the backoff, then the flow is replaced. */
  async _rebind() {
    this._link.noteRebind(this._now(), this._jitter(this.linkSupervision.rebindJitter));
    return this._replaceTransport();
  }

  /** Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new. */
  async _replaceTransport() {
    if (this._udp !== null) this._udp.close();
    this._udp = null;
    return (await this._openIfNeeded()) !== null;
  }

  /**
   * The current flow, or a new one when there is none or it broke. An open that fails or overruns the rebind
   * limit leaves no flow: the send counts as unanswered and the next attempt follows the backoff.
   */
  async _openIfNeeded() {
    const current = this._udp;
    if (current !== null && !current.isBroken) return current;
    if (current !== null) current.close();
    this._udp = null;
    const fresh = this._transportFactory(this.udpAddress);
    const opening = fresh.open();
    opening.catch(() => {}); // an open that fails after the limit is reported below, never unhandled
    const limit = this.linkSupervision.rebindTimeout;
    let timer = null;
    try {
      await Promise.race([opening, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new UdpTransportFailure('offline',
          `UDP: no network path to the API after ${limit} s`)), limit * 1000);
        // Not unref'd: the send that opens the socket is waited for; the timer is cleared as soon as it opens.
      })]);
    } catch (error) {
      fresh.close(); // a socket that opens after the limit is closed by the transport, never leaked
      this._warn(UdpTransportFailure.classify(error).message);
      return null;
    } finally {
      clearTimeout(timer);
    }
    this._udp = fresh;
    return fresh;
  }

  _changed(state) {
    if (state !== null && typeof this._observer.stateChanged === 'function') this._observer.stateChanged(state);
  }

  _warn(message) {
    if (!this._link.shouldWarn(this._now())) return;
    log('%s', message);
    if (typeof this._observer.warning === 'function') this._observer.warning(message);
  }
}

if (typeof Symbol.asyncDispose === 'symbol') {
  // `await using client = new SafeSkyNetworkClient(key)` closes the client at the end of the block.
  SafeSkyNetworkClient.prototype[Symbol.asyncDispose] = function dispose() { return this.close(); };
}
