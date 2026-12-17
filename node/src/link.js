// Link supervision (API specification 4.8): keeps the UDP link alive in flight.
//
// The only proof the link works is a reply from the server. Five seconds without a reply (since the last reply or,
// before any reply, since the first send), noticed at an unanswered send, make the link lost and rebind the
// socket (close, resolve the host again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
// reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
// counted. The app reads the state instead of catching a stream of errors.
//
// LinkSupervisor is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
// the libraries README (one folder up) run deterministically. The client owns one and drives it at every send.

import dgram from 'node:dgram';
import { lookup } from 'node:dns/promises';

/** The state of the UDP link, as the client sees it from the replies of the API. */
export const LinkState = Object.freeze({
  /** No reply yet since the client started. */
  CONNECTING: 'connecting',
  /** The last send was answered. */
  CONNECTED: 'connected',
  /** Sends went unanswered, under five seconds of silence since the last reply. */
  DEGRADED: 'degraded',
  /** Five seconds without a reply; the client rebinds the socket with a backoff. */
  LOST: 'lost',
  /** The API answered that the key is revoked or suspended: the link works, the key does not. */
  KEY_REVOKED: 'key_revoked',
});

/** The parameters of link supervision, those of the specification, identical in every library. Seconds. */
export const LINK_SUPERVISION_DEFAULTS = Object.freeze({
  silenceBeforeRebind: 5,
  minRebindInterval: 5,
  maxRebindInterval: 30,
  rebindJitter: 1,
  rebindTimeout: 10,
  startupGrace: 3,
  offlineWarningInterval: 30,
});

/** The options given, completed with the defaults and checked. */
export function linkSupervisionOptions(given = {}) {
  if ('unansweredBeforeRebind' in given) {
    // The count of 0.2.0, replaced by a duration on 8 December 2026: refused, never silently ignored.
    throw new TypeError('linkSupervision.unansweredBeforeRebind is gone: use silenceBeforeRebind, in seconds');
  }
  const options = { ...LINK_SUPERVISION_DEFAULTS, ...given };
  for (const [name, value] of Object.entries(options)) {
    if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) {
      throw new TypeError(`linkSupervision.${name}: a number of seconds, 0 or more`);
    }
  }
  if (options.maxRebindInterval < options.minRebindInterval) {
    throw new TypeError('linkSupervision.maxRebindInterval: at least minRebindInterval');
  }
  return Object.freeze(options);
}

const OFFLINE_CODES = new Set([
  'ENETUNREACH', 'ENETDOWN', 'EHOSTUNREACH', 'EHOSTDOWN', 'EADDRNOTAVAIL', 'ECONNREFUSED', 'ECONNRESET', 'EPERM',
  'ETIMEDOUT', 'EAGAIN', 'ENOTFOUND', 'EAI_AGAIN', 'EAI_NONAME', 'EAI_FAIL',
]);
const DEAD_CODES = new Set([
  'EBADF', 'ENOTCONN', 'EPIPE', 'ECANCELED', 'ENOTSOCK', 'ERR_SOCKET_DGRAM_NOT_RUNNING', 'ERR_SOCKET_CLOSED',
  'ERR_SOCKET_DGRAM_NOT_CONNECTED',
]);
const OFFLINE_TEXT = [
  'network is unreachable', 'network is down', 'no route to host', 'host is down', 'assign requested address',
  'connection refused', 'connection reset', 'operation not permitted', 'timed out', 'getaddrinfo',
];
const DEAD_TEXT = ['bad file descriptor', 'not running', 'socket is closed', 'socket closed', 'not connected', 'broken pipe'];

/** How a UDP transport failed, in the three classes of the specification. */
export class UdpTransportFailure extends Error {
  /**
   * @param {'offline'|'dead_socket'|'other'} kind offline is quiet and counts as unanswered, dead_socket rebinds
   *   at once, other is raised to the caller.
   */
  constructor(kind, message, cause) {
    super(message, cause !== undefined ? { cause } : undefined);
    this.name = 'UdpTransportFailure';
    this.kind = kind;
  }

  get isOffline() { return this.kind === 'offline'; }

  get isDeadSocket() { return this.kind === 'dead_socket'; }

  /** The three classes of the specification, from Node's error codes, the text of the message as a fallback. */
  static classify(error) {
    if (error instanceof UdpTransportFailure) return error;
    const text = `UDP: ${error?.message ?? error}`;
    const code = error?.code;
    if (OFFLINE_CODES.has(code)) return new UdpTransportFailure('offline', text, error);
    if (DEAD_CODES.has(code)) return new UdpTransportFailure('dead_socket', text, error);
    const lower = String(error?.message ?? error).toLowerCase();
    if (OFFLINE_TEXT.some((t) => lower.includes(t))) return new UdpTransportFailure('offline', text, error);
    if (DEAD_TEXT.some((t) => lower.includes(t))) return new UdpTransportFailure('dead_socket', text, error);
    return new UdpTransportFailure('other', text, error);
  }
}

/**
 * One UDP flow to the API: a datagram socket on an ephemeral port, the host resolved at open(). Tests inject a
 * fake with the same methods: open, send, next, drain, close, isBroken.
 */
export class DatagramTransport {
  constructor(address) {
    this.address = address;
    this._socket = null;
    this._target = null;
    this._mailbox = [];
    this._waiter = null;
    this._error = null;
    this._broken = false;
    this._closed = false;
  }

  get isBroken() { return this._broken; }

  /** Resolves the host and binds a socket on a new local port. */
  async open() {
    // Resolved at every open: a rebind after a network change never reuses a stale address.
    const { address, family } = await lookup(this.address.host);
    if (this._closed) throw new UdpTransportFailure('dead_socket', 'UDP: closed while opening');
    const socket = dgram.createSocket(family === 6 ? 'udp6' : 'udp4');
    socket.on('message', (message) => {
      this._mailbox.push(message);
      this._wake();
    });
    socket.on('error', (error) => {
      // Node reports some send failures on the socket, not in the callback of send(): kept for the next send.
      this._error = error;
      this._broken = true;
      this._wake();
    });
    await new Promise((resolve, reject) => {
      socket.once('error', reject);
      socket.bind(0, () => {
        socket.off('error', reject);
        resolve();
      });
    });
    socket.unref(); // an idle client never keeps the process alive
    if (this._closed) {
      // Closed while opening (the rebind limit passed): never leaked.
      socket.close();
      throw new UdpTransportFailure('dead_socket', 'UDP: closed while opening');
    }
    this._socket = socket;
    this._target = address;
  }

  /** Sends one datagram. Rejects with the platform's error, classified by UdpTransportFailure.classify. */
  send(datagram) {
    return new Promise((resolve, reject) => {
      if (this._socket === null) {
        reject(new UdpTransportFailure('dead_socket', 'UDP: the socket is closed'));
        return;
      }
      if (this._error !== null) {
        const earlier = this._error;
        this._error = null;
        reject(earlier);
        return;
      }
      this._socket.send(datagram, this.address.port, this._target, (error) => (error ? reject(error) : resolve()));
    });
  }

  /** The next datagram received, or null when none came within `timeout` seconds or the flow is broken. */
  next(timeout) {
    if (this._mailbox.length > 0) return Promise.resolve(this._mailbox.shift());
    if (this._closed || this._broken || this._socket === null || timeout <= 0) return Promise.resolve(null);
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        this._waiter = null;
        resolve(this._mailbox.length > 0 ? this._mailbox.shift() : null);
      }, timeout * 1000);
      // Not unref'd: while a send waits for its reply (1.5 s at most), the process stays alive to receive it, even
      // when nothing else is pending. The socket itself is unref'd, so an idle client never keeps a program alive.
      this._waiter = () => {
        clearTimeout(timer);
        this._waiter = null;
        resolve(this._mailbox.length > 0 ? this._mailbox.shift() : null);
      };
    });
  }

  _wake() {
    const waiter = this._waiter;
    if (waiter !== null) waiter();
  }

  /** Drops late replies to an earlier datagram. */
  drain() {
    this._mailbox.length = 0;
  }

  close() {
    this._closed = true;
    const socket = this._socket;
    this._socket = null;
    if (socket !== null) {
      try {
        socket.close();
      } catch {
        // Already closed.
      }
    }
    this._wake();
  }
}

/** The state machine of link supervision. Times are a monotonic clock in seconds. */
export class LinkSupervisor {
  constructor(options) {
    this.options = options;
    this.state = LinkState.CONNECTING;
    this.unanswered = 0;
    this.rebinds = 0;
    this.lastReplyAt = null;
    this._nextRebindAt = null;
    this._firstSendAt = null;
    this._rebindRequested = false;
    this._lastNetwork = null;
    this._lastWarningAt = null;
  }

  /** Marks a send about to go; the startup grace counts from the first one. */
  noteSend(now) {
    if (this._firstSendAt === null) this._firstSendAt = now;
  }

  /**
   * Whether the socket must be rebound now: a platform signal asked for it, or the link is lost and the backoff
   * allows another attempt.
   */
  rebindDue(now) {
    if (this._rebindRequested) return true;
    if (this.state !== LinkState.LOST) return false;
    return this._nextRebindAt === null || now >= this._nextRebindAt;
  }

  /** The silence: seconds since the last reply or, before any reply, since the first send. */
  silence(now) {
    const since = this.lastReplyAt ?? this._firstSendAt;
    return since === null ? 0 : now - since;
  }

  /** Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and so on. */
  noteRebind(now, jitter) {
    this._rebindRequested = false;
    this.rebinds += 1;
    const base = Math.min(this.options.minRebindInterval * 2 ** (this.rebinds - 1), this.options.maxRebindInterval);
    this._nextRebindAt = now + Math.max(base + jitter, 0);
  }

  /** A reply came back: the link works. Returns the new state when it changed, else null. */
  noteReply(now, keyRevoked = false) {
    this.unanswered = 0;
    this.rebinds = 0;
    this._nextRebindAt = null;
    this._rebindRequested = false;
    this.lastReplyAt = now;
    return this._transition(keyRevoked ? LinkState.KEY_REVOKED : LinkState.CONNECTED);
  }

  /**
   * A send got no reply (or could not leave). The silence decides: at silenceBeforeRebind or more the link is
   * lost, under it degraded. Returns the new state when it changed, else null.
   */
  noteUnanswered(now) {
    this.unanswered += 1;
    if (this.silence(now) >= this.options.silenceBeforeRebind) return this._transition(LinkState.LOST);
    // Before the first reply the client is still connecting, not degraded.
    if (this.lastReplyAt === null && this.state === LinkState.CONNECTING) return null;
    return this._transition(LinkState.DEGRADED);
  }

  /**
   * The platform says the network changed. Ignored during the startup grace and before the first send, and when
   * `network` names the network of the previous signal (the same network reported again). Returns whether it was
   * taken into account.
   */
  noteNetworkChanged(now, network = null) {
    if (network !== null && network !== undefined) {
      // The identity is recorded even during the grace: the same network reported later is still a repeat.
      if (network === this._lastNetwork) return false;
      this._lastNetwork = network;
    }
    if (this._firstSendAt === null || now - this._firstSendAt < this.options.startupGrace) return false;
    this.rebinds = 0;
    this._nextRebindAt = null;
    this._rebindRequested = true;
    return true;
  }

  /** Whether an offline warning may be emitted now (one per offlineWarningInterval). */
  shouldWarn(now) {
    if (this._lastWarningAt !== null && now - this._lastWarningAt < this.options.offlineWarningInterval) return false;
    this._lastWarningAt = now;
    return true;
  }

  status(now) {
    return {
      state: this.state,
      unansweredSends: this.unanswered,
      rebinds: this.rebinds,
      secondsSinceLastReply: this.lastReplyAt === null ? null : now - this.lastReplyAt,
    };
  }

  _transition(next) {
    if (next === this.state) return null;
    this.state = next;
    return next;
  }
}
