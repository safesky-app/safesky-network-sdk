// The shared link scenarios of the libraries README (S1 to S15), against a fake transport and a fake clock: no test
// sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send in
// Node never blocks (its callback reports the outcome).

import assert from 'node:assert/strict';
import { afterEach, beforeEach, describe, it } from 'node:test';
import { setTimeout as sleep } from 'node:timers/promises';

import { LinkState, RefusedError, SafeSkyNetworkClient, TransportError } from '../src/index.js';
import { encodeBinaryRefusal, encodeBinaryReply } from '../src/codec.js';
import { UdpTransportFailure } from '../src/link.js';

const KEY = 'ssn_test_unittest0000000000000000000000000000000000';
const OTHER = {
  id: 'SN0123456789', latitude: 50.7, longitude: 4.4, altitude: 600, lastUpdate: 1763200000, groundSpeed: 30,
  course: 90, aircraftType: 'GLIDER', status: 'AIRBORNE', distance: 1500,
};

const withCode = (code, message) => Object.assign(new Error(message), { code });

/** The fake link: makes the transports, scripts them, counts the opens and gives a new local port each time.
 * A behaviour is a string, or ['refuse', refusal], or ['hold', seconds]; the last one repeats. */
class FakeLink {
  constructor() {
    this.script = ['reply'];
    this.transports = [];
    this.sent = [];
    this.openFails = false;
    this.openHangs = 0;
  }

  get opens() { return this.transports.length; }

  set(...behaviours) { this.script = [...behaviours]; }

  next() { return this.script.length > 1 ? this.script.shift() : this.script[0]; }

  make() {
    const transport = new FakeTransport(this, 40000 + this.transports.length + 1);
    this.transports.push(transport);
    return transport;
  }
}

class FakeTransport {
  constructor(link, port) {
    this.link = link;
    this.port = port;
    this.mailbox = [];
    this.broken = false;
    this.closes = 0;
  }

  get isBroken() { return this.broken; }

  async open() {
    if (this.link.openFails) throw withCode('ENETUNREACH', 'connect ENETUNREACH');
    if (this.link.openHangs > 0) await sleep(this.link.openHangs * 1000);
  }

  async send(datagram) {
    this.link.sent.push(datagram);
    const behaviour = this.link.next();
    const kind = Array.isArray(behaviour) ? behaviour[0] : behaviour;
    switch (kind) {
      case 'reply': this.mailbox.push(encodeBinaryReply(1, 1, [OTHER])); break;
      case 'silent': break;
      case 'refuse': this.mailbox.push(encodeBinaryRefusal(behaviour[1])); break;
      case 'offline': throw withCode('ENETUNREACH', 'send ENETUNREACH');
      case 'dead': this.broken = true; throw withCode('EBADF', 'send EBADF');
      case 'other': throw withCode('EACCES', 'send EACCES');
      case 'hold': await sleep(behaviour[1] * 1000); throw withCode('ENETUNREACH', 'send ENETUNREACH');
      default: throw new Error(`unknown behaviour ${kind}`);
    }
  }

  async next() { return this.mailbox.length > 0 ? this.mailbox.shift() : null; }

  drain() { this.mailbox.length = 0; }

  close() { this.closes += 1; }
}

class FakeClock {
  constructor() { this.now = 1_000_000; }

  advance(seconds) { this.now += seconds; }
}

describe('link supervision', () => {
  let link;
  let clock;
  let states;
  let warnings;
  let client;
  let tick = 0;

  /** A position of the same aircraft with a fix one second newer than the previous one. */
  const fix = (id = 'link-1') => {
    tick += 1;
    return {
      id, latitude: 50.6943, longitude: 4.3907, altitude: 450, groundSpeed: 42, course: 270,
      aircraftType: 'MOTORPLANE', lastUpdate: 1763200000 + tick,
    };
  };

  beforeEach(() => {
    link = new FakeLink();
    clock = new FakeClock();
    states = [];
    warnings = [];
    tick = 0;
    client = new SafeSkyNetworkClient(KEY, {
      udpAddress: { host: 'udp.test', port: 52100 }, minInterval: 0, linkSupervision: { rebindTimeout: 0.05 },
    });
    client._useTestHooks({ clock: () => clock.now, transportFactory: () => link.make(), jitter: () => 0.5 });
    client.setLinkObserver({ stateChanged: (s) => states.push(s), warning: (m) => warnings.push(m) });
  });

  afterEach(async () => {
    await client.close();
  });

  /** A first reply: the link is connected on its first socket. */
  async function connect() {
    const first = await client.sendPosition(fix());
    assert.equal(first.accepted, true);
    assert.equal(first.link.state, LinkState.CONNECTED);
    assert.equal(link.opens, 1);
  }

  /**
   * Unanswered sends 2 s apart, as the shared scenarios ask (the fake sends are instantaneous, so the clock is
   * advanced before each one): the 1st and 2nd are at 2 and 4 s of silence, the 3rd at 6 s. Returns the last result.
   */
  async function sendQuiet(n) {
    let last = null;
    for (let i = 0; i < n; i++) {
      clock.advance(2);
      last = await client.sendPosition(fix());
    }
    return last;
  }

  it('link_s1_quiet_link', async () => {
    await connect();
    link.set('silent');
    clock.advance(2);
    const r1 = await client.sendPosition(fix());
    assert.equal(r1.accepted, null);
    assert.equal(r1.link.state, LinkState.DEGRADED);
    assert.equal(r1.link.unansweredSends, 1);
    assert.equal(link.opens, 1, 'the first unanswered send, at 2 s of silence, does not rebind');
    clock.advance(2);
    const r2 = await client.sendPosition(fix());
    assert.equal(r2.link.state, LinkState.DEGRADED);
    assert.equal(link.opens, 1, 'the second unanswered send, at 4 s of silence, does not rebind');
    clock.advance(2);
    const r3 = await client.sendPosition(fix());
    assert.equal(r3.link.state, LinkState.LOST);
    assert.equal(r3.link.unansweredSends, 3);
    assert.equal(r3.link.rebinds, 1);
    assert.equal(r3.link.secondsSinceLastReply, 6);
    assert.equal(link.opens, 2, 'the unanswered send at 6 s of silence rebinds: a new transport, the host resolved again');
    assert.equal(new Set(link.transports.map((t) => t.port)).size, 2, 'the local port is new');
    assert.equal(link.transports[0].closes, 1, 'the old socket is closed once');
  });

  it('link_s2_backoff', async () => {
    await connect();
    link.set('silent');
    await sendQuiet(3);
    assert.equal(link.opens, 2);
    // The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
    // here). Sends in between go on through the current socket.
    for (const [expected, interval] of [[3, 5], [4, 10], [5, 20], [6, 30], [7, 30]]) {
      const before = link.sent.length;
      clock.advance(interval + 0.4);
      await client.sendPosition(fix());
      assert.equal(link.opens, expected - 1, `no rebind ${interval + 0.4} s after the previous one`);
      assert.equal(link.sent.length, before + 1, 'the send went on through the current socket');
      clock.advance(0.1);
      await client.sendPosition(fix());
      assert.equal(link.opens, expected, `a rebind ${interval + 0.5} s after the previous one`);
    }
  });

  it('link_s3_reply_resets', async () => {
    await connect();
    link.set('silent');
    await sendQuiet(3);
    clock.advance(5.5);
    await client.sendPosition(fix());
    assert.equal(link.opens, 3);
    link.set('reply');
    const back = await client.sendPosition(fix());
    assert.equal(back.link.state, LinkState.CONNECTED);
    assert.equal(back.link.unansweredSends, 0);
    assert.equal(back.link.rebinds, 0);
    assert.equal(back.link.secondsSinceLastReply, 0);
    // The next outage starts again at the first interval, and the silence counts from the new reply.
    link.set('silent');
    await sendQuiet(3);
    assert.equal(link.opens, 4);
    clock.advance(5.4);
    await client.sendPosition(fix());
    assert.equal(link.opens, 4);
    clock.advance(0.1);
    await client.sendPosition(fix());
    assert.equal(link.opens, 5);
  });

  it('link_s4_refusal_is_life', async () => {
    await connect();
    link.set('silent', 'silent', ['refuse', { status: 422, reason: 'units', field: 'altitude', message: 'm' }]);
    await sendQuiet(2);
    await assert.rejects(client.sendPosition(fix()), (e) => e instanceof RefusedError && e.reason === 'units');
    const status = client.linkStatus;
    assert.equal(status.state, LinkState.CONNECTED);
    assert.equal(status.unansweredSends, 0);
    assert.equal(link.opens, 1, 'a refusal is a reply: no rebind');
  });

  it('link_s5_platform_signal', async () => {
    await connect();
    // Within the startup grace the signal changes nothing.
    clock.advance(2.9);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    assert.equal(link.opens, 1);
    // After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
    clock.advance(0.1);
    link.set('silent');
    await sendQuiet(3);
    assert.equal(link.opens, 2);
    clock.advance(1);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    assert.equal(link.opens, 3, 'the next send rebinds first');
    clock.advance(5.4);
    await client.sendPosition(fix());
    assert.equal(link.opens, 3);
    clock.advance(0.1);
    await client.sendPosition(fix());
    assert.equal(link.opens, 4);
  });

  it('link_s6_rebind_fails', async () => {
    await connect();
    link.set('silent');
    link.openFails = true;
    await sendQuiet(3);
    assert.equal(link.transports[0].closes, 1, 'the old socket is closed exactly once');
    assert.equal(link.opens, 2);
    assert.equal(link.transports[1].closes, 1, 'the transport that refused to open is not left half open');
    // The client stays usable: the send returns unanswered, and a rebind follows the backoff.
    link.openFails = false;
    link.openHangs = 0.2;
    clock.advance(5.5);
    const held = await client.sendPosition(fix());
    assert.equal(held.accepted, null);
    assert.equal(held.link.state, LinkState.LOST);
    assert.equal(held.link.rebinds, 2);
    assert.equal(link.transports[2].closes, 1, 'a transport that overran the limit is closed, not leaked');
    link.openHangs = 0;
    link.set('reply');
    clock.advance(10.5);
    const back = await client.sendPosition(fix());
    assert.equal(back.link.state, LinkState.CONNECTED);
  });

  it('link_s7_dead_socket', async () => {
    await connect();
    link.set('dead', 'reply');
    const dead = await client.sendPosition(fix());
    assert.equal(dead.accepted, null);
    assert.equal(dead.link.state, LinkState.DEGRADED);
    assert.equal(dead.link.rebinds, 0, 'a dead socket is replaced outside the backoff');
    assert.equal(link.opens, 2, 'the socket is replaced at once');
    assert.equal(link.transports[0].closes, 1);
    const back = await client.sendPosition(fix());
    assert.equal(back.link.state, LinkState.CONNECTED);
    assert.equal(link.sent.length, 3, 'connect, the dead send, the next one: the dead send was not retried');
  });

  it('link_s8_offline_errors_are_quiet', async () => {
    await connect();
    link.set('offline');
    await sendQuiet(5);
    const status = client.linkStatus;
    assert.equal(status.state, LinkState.LOST);
    assert.equal(status.unansweredSends, 5);
    assert.equal(warnings.length, 1, 'one warning in 30 s whatever the number of sends');
    clock.advance(30);
    await client.sendPosition(fix());
    assert.equal(warnings.length, 2);
  });

  it('link_s9_other_errors_surface', async () => {
    await connect();
    link.set('other');
    await assert.rejects(client.sendPosition(fix()), (e) => e instanceof TransportError && /EACCES/.test(e.message));
    const status = client.linkStatus;
    assert.equal(status.state, LinkState.CONNECTED);
    assert.equal(status.unansweredSends, 0);
  });

  it('link_s11_replace_never_queue', async () => {
    await connect();
    link.set(['hold', 0.3], 'reply');
    const [a, b, c] = [fix(), fix(), fix()];
    const first = client.sendPosition(a);
    await sleep(50);
    const second = client.sendPosition(b);
    await sleep(50);
    const third = client.sendPosition(c);
    const results = await Promise.all([first, second, third]);
    assert.equal(results[0].accepted, null, 'the held send returned unanswered');
    assert.equal(results[1].skipped, true, 'the older waiting position was replaced');
    assert.equal(results[2].accepted, true, 'the newest position went');
    assert.equal(link.sent.length, 3, 'connect, the held send, the newest: never the replaced one');
  });

  it('link_s12_state_is_exposed', async () => {
    await connect();
    link.set('silent');
    await sendQuiet(3);
    link.set('reply');
    const back = await client.sendPosition(fix());
    assert.equal(back.link.state, LinkState.CONNECTED);
    assert.deepEqual(states, [LinkState.CONNECTED, LinkState.DEGRADED, LinkState.LOST, LinkState.CONNECTED]);
  });

  it('link_s13_clock_jumps_are_ignored', async () => {
    await connect();
    clock.advance(3600);
    const later = await client.sendPosition(fix());
    assert.equal(later.link.state, LinkState.CONNECTED);
    assert.equal(link.opens, 1, 'time alone never rebinds: only unanswered sends do');
    // The clock is the monotonic one: an hour on it is an hour without a reply, so the unanswered send after it is
    // lost and rebinds (it stayed degraded while the threshold was a count of sends).
    link.set('silent');
    const quiet = await sendQuiet(1);
    assert.equal(quiet.link.state, LinkState.DEGRADED);
    clock.advance(3600);
    const lost = await client.sendPosition(fix());
    assert.equal(lost.link.state, LinkState.LOST);
    assert.equal(lost.link.rebinds, 1);
    assert.equal(link.opens, 2);
  });

  it('five seconds of silence make the first unanswered send lost at once', async () => {
    await connect();
    link.set('silent');
    clock.advance(5);
    const r1 = await client.sendPosition(fix());
    assert.equal(r1.link.state, LinkState.LOST, 'lost directly, never degraded');
    assert.equal(r1.link.unansweredSends, 1);
    assert.equal(r1.link.rebinds, 1);
    assert.equal(link.opens, 2, 'and the socket is rebound inside that send');
    assert.deepEqual(states, [LinkState.CONNECTED, LinkState.LOST]);
  });

  it('link_s14_key_revoked', async () => {
    await connect();
    link.set(['refuse', { status: 403, reason: 'key_revoked', field: null, message: 'This key is revoked.' }]);
    for (let i = 0; i < 2; i++) {
      await assert.rejects(client.sendPosition(fix()),
        (e) => e instanceof RefusedError && e.reason === 'key_revoked' && e.status === 403);
    }
    const status = client.linkStatus;
    assert.equal(status.state, LinkState.KEY_REVOKED);
    assert.equal(link.opens, 1, 'the link works, the key does not: no rebind');
    assert.deepEqual(states, [LinkState.CONNECTED, LinkState.KEY_REVOKED]);
    link.set('reply');
    const back = await client.sendPosition(fix());
    assert.equal(back.link.state, LinkState.CONNECTED);
  });

  it('link_s15_repeated_platform_signal', async () => {
    await connect();
    // The first report of a network is recorded, even during the grace.
    client.notifyNetworkChanged('100:cellular');
    clock.advance(3.1);
    link.set('silent');
    await sendQuiet(3);
    assert.equal(link.opens, 2);
    // The same network reported again, after the grace, changes nothing: the backoff holds.
    clock.advance(1);
    client.notifyNetworkChanged('100:cellular');
    await client.sendPosition(fix());
    assert.equal(link.opens, 2, 'a repeated signal for the same network does not rebind');
    // Another network does.
    client.notifyNetworkChanged('101:wifi');
    await client.sendPosition(fix());
    assert.equal(link.opens, 3, 'a new network rebinds at the next send');
    // Without an identity, every signal counts, as before.
    clock.advance(1);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    assert.equal(link.opens, 4);
  });

  it('before the first reply the state stays connecting, then lost', async () => {
    // The silence counts from the first send, whose own silence is 0: the clock advances 2.5 s between the sends,
    // so the second is at 2.5 s and still connecting, the third at 5 s is lost.
    link.set('silent');
    const r1 = await client.sendPosition(fix());
    assert.equal(r1.link.state, LinkState.CONNECTING);
    clock.advance(2.5);
    const r2 = await client.sendPosition(fix());
    assert.equal(r2.link.state, LinkState.CONNECTING);
    assert.equal(link.opens, 1);
    clock.advance(2.5);
    const r3 = await client.sendPosition(fix());
    assert.equal(r3.link.state, LinkState.LOST);
    assert.equal(r3.link.unansweredSends, 3);
    assert.equal(r3.link.secondsSinceLastReply, null);
    assert.equal(link.opens, 2);
    assert.deepEqual(states, [LinkState.LOST]);
  });

  it('the platform errors are classified', () => {
    const kind = (e) => UdpTransportFailure.classify(e).kind;
    assert.equal(kind(withCode('ENETUNREACH', 'send ENETUNREACH')), 'offline');
    assert.equal(kind(withCode('EPERM', 'send EPERM')), 'offline');
    assert.equal(kind(withCode('ENOTFOUND', 'getaddrinfo ENOTFOUND udp.safesky-network.com')), 'offline');
    assert.equal(kind(withCode('EAI_AGAIN', 'getaddrinfo EAI_AGAIN')), 'offline');
    assert.equal(kind(withCode('EBADF', 'send EBADF')), 'dead_socket');
    assert.equal(kind(withCode('ERR_SOCKET_DGRAM_NOT_RUNNING', 'Not running')), 'dead_socket');
    assert.equal(kind(withCode('EACCES', 'send EACCES')), 'other');
    assert.equal(kind(withCode('EADDRINUSE', 'bind EADDRINUSE')), 'other');
  });
});
