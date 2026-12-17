// The shared link scenarios of sdk/README.md (S1 to S14), against a fake transport and a fake clock: no test
// sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send in
// dart:io never blocks (a send the OS does not take returns 0 and counts as offline).

import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'package:safesky_network/safesky_network.dart';
import 'package:safesky_network/src/client.dart' show useTestHooks;
import 'package:safesky_network/src/codec.dart' as codec;
import 'package:safesky_network/src/link.dart' show UdpTransport, UdpTransportFailure;
import 'package:test/test.dart';

const key = 'ssn_test_unittest0000000000000000000000000000000000';
const other = TrafficItem(
    id: 'SN0123456789',
    latitude: 50.7,
    longitude: 4.4,
    altitude: 600,
    lastUpdate: 1763200000,
    groundSpeed: 30,
    course: 90,
    aircraftType: 'GLIDER',
    status: 'AIRBORNE',
    distance: 1500);

/// What the fake transport does with the next send.
sealed class Behaviour {
  const Behaviour();
}

class Reply extends Behaviour {
  const Reply();
}

class Silent extends Behaviour {
  const Silent();
}

class Refuse extends Behaviour {
  final Refusal refusal;
  const Refuse(this.refusal);
}

class Offline extends Behaviour {
  const Offline();
}

class DeadSocket extends Behaviour {
  const DeadSocket();
}

class Other extends Behaviour {
  const Other();
}

class Hold extends Behaviour {
  final Duration duration;
  const Hold(this.duration);
}

/// The fake link: makes the transports, scripts them, counts the opens and gives a new local port each time.
class FakeLink {
  List<Behaviour> script = [const Reply()];
  final List<FakeTransport> transports = [];
  final List<Uint8List> sent = [];
  bool openFails = false;
  Duration openHangs = Duration.zero;

  int get opens => transports.length;

  void set(List<Behaviour> behaviours) => script = List.of(behaviours);

  /// The next behaviour; the last one repeats.
  Behaviour next() => script.length > 1 ? script.removeAt(0) : script[0];

  FakeTransport make(UdpAddress address) {
    final transport = FakeTransport(this, 40000 + transports.length + 1);
    transports.add(transport);
    return transport;
  }
}

class FakeTransport implements UdpTransport {
  final FakeLink link;
  final int port;
  final List<Uint8List> mailbox = [];
  bool broken = false;
  int closes = 0;

  FakeTransport(this.link, this.port);

  @override
  bool get isBroken => broken;

  @override
  Future<void> open() async {
    if (link.openFails) throw const SocketException('Network is unreachable');
    if (link.openHangs > Duration.zero) await Future<void>.delayed(link.openHangs);
  }

  @override
  Future<void> send(Uint8List datagram) async {
    link.sent.add(datagram);
    switch (link.next()) {
      case Reply():
        mailbox.add(codec.encodeBinaryReply(1, 1, [other]));
      case Silent():
        break;
      case Refuse(:final refusal):
        mailbox.add(codec.encodeBinaryRefusal(refusal));
      case Offline():
        throw const SocketException('Send failed', osError: OSError('Network is unreachable', 51));
      case DeadSocket():
        broken = true;
        throw const SocketException('Send failed', osError: OSError('Bad file descriptor', 9));
      case Other():
        throw const SocketException('Send failed', osError: OSError('Permission denied', 13));
      case Hold(:final duration):
        await Future<void>.delayed(duration);
        throw const SocketException('Network is unreachable');
    }
  }

  @override
  Future<Uint8List?> next(Duration timeout) async => mailbox.isEmpty ? null : mailbox.removeAt(0);

  @override
  void drain() => mailbox.clear();

  @override
  void close() => closes++;
}

/// A monotonic clock the tests move by hand.
class FakeClock {
  Duration now = const Duration(days: 1);

  void advance(double seconds) => now += Duration(microseconds: (seconds * 1e6).round());
}

void main() {
  late FakeLink link;
  late FakeClock clock;
  late List<LinkState> states;
  late List<String> warnings;
  late SafeSkyNetworkClient client;
  var tick = 0;

  /// A position of the same aircraft with a fix one second newer than the previous one.
  Position fix([String id = 'link-1']) {
    tick += 1;
    return Position(
        id: id,
        latitude: 50.6943,
        longitude: 4.3907,
        altitude: 450,
        groundSpeed: 42,
        course: 270,
        aircraftType: 'MOTORPLANE',
        lastUpdate: 1763200000 + tick);
  }

  SafeSkyNetworkClient makeClient() {
    final c = SafeSkyNetworkClient(key,
        udpAddress: const UdpAddress('udp.test', 52100),
        minInterval: Duration.zero,
        linkSupervision: const LinkSupervisionOptions(rebindTimeout: Duration(milliseconds: 50)));
    useTestHooks(c,
        clock: () => clock.now, transportFactory: link.make, jitter: (_) => const Duration(milliseconds: 500));
    c.setLinkObserver(LinkObserver(stateChanged: states.add, warning: warnings.add));
    return c;
  }

  setUp(() {
    link = FakeLink();
    clock = FakeClock();
    states = [];
    warnings = [];
    tick = 0;
    client = makeClient();
  });

  tearDown(() => client.close());

  /// [count] unanswered sends 2 s apart: 2 s and 4 s of silence are degraded, 6 s is lost.
  Future<void> quiet(int count) async {
    for (var i = 0; i < count; i++) {
      clock.advance(2);
      await client.sendPosition(fix());
    }
  }

  /// A first reply: the link is connected on its first socket.
  Future<void> connect() async {
    final first = await client.sendPosition(fix());
    expect(first.accepted, isTrue);
    expect(first.link?.state, LinkState.connected);
    expect(link.opens, 1);
  }

  test('link_s1_quiet_link', () async {
    await connect();
    link.set([const Silent()]);
    clock.advance(2);
    final r1 = await client.sendPosition(fix());
    expect(r1.accepted, isNull);
    expect(r1.link?.state, LinkState.degraded);
    expect(r1.link?.unansweredSends, 1);
    expect(link.opens, 1, reason: '2 s of silence: no rebind');
    clock.advance(2);
    final r2 = await client.sendPosition(fix());
    expect(r2.link?.state, LinkState.degraded);
    expect(link.opens, 1, reason: '4 s of silence: no rebind');
    clock.advance(2);
    final r3 = await client.sendPosition(fix());
    expect(r3.link?.state, LinkState.lost);
    expect(r3.link?.unansweredSends, 3);
    expect(r3.link?.rebinds, 1);
    expect(link.opens, 2,
        reason: '6 s of silence: the link is lost and rebinds, a new transport, the host resolved again');
    expect(link.transports.map((t) => t.port).toSet().length, 2, reason: 'the local port is new');
    expect(link.transports[0].closes, 1, reason: 'the old socket is closed once');
  });

  test('link_s2_backoff', () async {
    await connect();
    link.set([const Silent()]);
    await quiet(3);
    expect(link.opens, 2);
    // The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
    // here). Sends in between go on through the current socket.
    for (final (expected, interval) in [(3, 5.0), (4, 10.0), (5, 20.0), (6, 30.0), (7, 30.0)]) {
      final before = link.sent.length;
      clock.advance(interval + 0.4);
      await client.sendPosition(fix());
      expect(link.opens, expected - 1, reason: 'no rebind ${interval + 0.4} s after the previous one');
      expect(link.sent.length, before + 1, reason: 'the send went on through the current socket');
      clock.advance(0.1);
      await client.sendPosition(fix());
      expect(link.opens, expected, reason: 'a rebind ${interval + 0.5} s after the previous one');
    }
  });

  test('link_s3_reply_resets', () async {
    await connect();
    link.set([const Silent()]);
    await quiet(3);
    clock.advance(5.5);
    await client.sendPosition(fix());
    expect(link.opens, 3);
    link.set([const Reply()]);
    final back = await client.sendPosition(fix());
    expect(back.link?.state, LinkState.connected);
    expect(back.link?.unansweredSends, 0);
    expect(back.link?.rebinds, 0);
    expect(back.link?.sinceLastReply, Duration.zero);
    // The next outage starts again at the first interval.
    link.set([const Silent()]);
    await quiet(3);
    expect(link.opens, 4);
    clock.advance(5.4);
    await client.sendPosition(fix());
    expect(link.opens, 4);
    clock.advance(0.1);
    await client.sendPosition(fix());
    expect(link.opens, 5);
  });

  test('link_s4_refusal_is_life', () async {
    await connect();
    link.set([
      const Silent(),
      const Silent(),
      const Refuse(Refusal(status: 422, reason: 'units', field: 'altitude', message: 'm')),
    ]);
    await client.sendPosition(fix());
    await client.sendPosition(fix());
    await expectLater(
        client.sendPosition(fix()), throwsA(isA<RefusedException>().having((e) => e.reason, 'reason', 'units')));
    final status = client.linkStatus;
    expect(status.state, LinkState.connected);
    expect(status.unansweredSends, 0);
    expect(link.opens, 1, reason: 'a refusal is a reply: no rebind');
  });

  test('link_s5_platform_signal', () async {
    await connect();
    // Within the startup grace the signal changes nothing.
    clock.advance(2.9);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    expect(link.opens, 1);
    // After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
    clock.advance(0.1);
    link.set([const Silent()]);
    await quiet(3);
    expect(link.opens, 2);
    clock.advance(1);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    expect(link.opens, 3, reason: 'the next send rebinds first');
    clock.advance(5.4);
    await client.sendPosition(fix());
    expect(link.opens, 3);
    clock.advance(0.1);
    await client.sendPosition(fix());
    expect(link.opens, 4);
  });

  test('link_s6_rebind_fails', () async {
    await connect();
    link.set([const Silent()]);
    link.openFails = true;
    await quiet(3);
    expect(link.transports[0].closes, 1, reason: 'the old socket is closed exactly once');
    expect(link.opens, 2);
    expect(link.transports[1].closes, 1, reason: 'the transport that refused to open is not left half open');
    // The client stays usable: the send returns unanswered, and a rebind follows the backoff.
    link.openFails = false;
    link.openHangs = const Duration(milliseconds: 200);
    clock.advance(5.5);
    final held = await client.sendPosition(fix());
    expect(held.accepted, isNull);
    expect(held.link?.state, LinkState.lost);
    expect(held.link?.rebinds, 2);
    expect(link.transports[2].closes, 1, reason: 'a transport that overran the limit is closed, not leaked');
    link.openHangs = Duration.zero;
    link.set([const Reply()]);
    clock.advance(10.5);
    final back = await client.sendPosition(fix());
    expect(back.link?.state, LinkState.connected);
  });

  test('link_s7_dead_socket', () async {
    await connect();
    link.set([const DeadSocket(), const Reply()]);
    final dead = await client.sendPosition(fix());
    expect(dead.accepted, isNull);
    expect(dead.link?.state, LinkState.degraded);
    expect(dead.link?.rebinds, 0, reason: 'a dead socket is replaced outside the backoff');
    expect(link.opens, 2, reason: 'the socket is replaced at once');
    expect(link.transports[0].closes, 1);
    final back = await client.sendPosition(fix());
    expect(back.link?.state, LinkState.connected);
    expect(link.sent.length, 3, reason: 'connect, the dead send, the next one: the dead send was not retried');
  });

  test('link_s8_offline_errors_are_quiet', () async {
    await connect();
    link.set([const Offline()]);
    await quiet(5);
    final status = client.linkStatus;
    expect(status.state, LinkState.lost);
    expect(status.unansweredSends, 5);
    expect(warnings.length, 1, reason: 'one warning in 30 s whatever the number of sends');
    clock.advance(30);
    await client.sendPosition(fix());
    expect(warnings.length, 2);
  });

  test('link_s9_other_errors_surface', () async {
    await connect();
    link.set([const Other()]);
    await expectLater(client.sendPosition(fix()),
        throwsA(isA<TransportException>().having((e) => e.message, 'message', contains('Permission denied'))));
    final status = client.linkStatus;
    expect(status.state, LinkState.connected);
    expect(status.unansweredSends, 0);
  });

  test('link_s11_replace_never_queue', () async {
    await connect();
    link.set([const Hold(Duration(milliseconds: 300)), const Reply()]);
    final a = fix(), b = fix(), c = fix();
    final first = client.sendPosition(a);
    await Future<void>.delayed(const Duration(milliseconds: 50));
    final second = client.sendPosition(b);
    await Future<void>.delayed(const Duration(milliseconds: 50));
    final third = client.sendPosition(c);
    final results = await Future.wait([first, second, third]);
    expect(results[0].accepted, isNull, reason: 'the held send returned unanswered');
    expect(results[1].skipped, isTrue, reason: 'the older waiting position was replaced');
    expect(results[2].accepted, isTrue, reason: 'the newest position went');
    expect(link.sent.length, 3, reason: 'connect, the held send, the newest: never the replaced one');
  });

  test('link_s12_state_is_exposed', () async {
    await connect();
    link.set([const Silent()]);
    await quiet(3);
    link.set([const Reply()]);
    final back = await client.sendPosition(fix());
    expect(back.link?.state, LinkState.connected);
    expect(states, [LinkState.connected, LinkState.degraded, LinkState.lost, LinkState.connected]);
  });

  test('link_s13_clock_jumps_are_ignored', () async {
    await connect();
    clock.advance(3600);
    final later = await client.sendPosition(fix());
    expect(later.link?.state, LinkState.connected);
    expect(link.opens, 1, reason: 'time alone never rebinds: only unanswered sends do');
    // The fake clock is the monotonic clock: an hour of it without a reply is an hour of silence, so the link is
    // lost. A wall clock change is never seen by the supervisor.
    link.set([const Silent()]);
    await client.sendPosition(fix());
    clock.advance(3600);
    final quiet = await client.sendPosition(fix());
    expect(quiet.link?.state, LinkState.lost);
    expect(quiet.link?.rebinds, 1);
    expect(link.opens, 2);
  });

  test('five seconds of silence make one unanswered send lost', () async {
    await connect();
    clock.advance(5);
    link.set([const Silent()]);
    final r = await client.sendPosition(fix());
    expect(r.link?.state, LinkState.lost, reason: 'lost at once, never degraded');
    expect(r.link?.unansweredSends, 1);
    expect(r.link?.rebinds, 1);
    expect(link.opens, 2);
    expect(states, [LinkState.connected, LinkState.lost]);
  });

  test('link_s14_key_revoked', () async {
    await connect();
    link.set([const Refuse(Refusal(status: 403, reason: 'key_revoked', message: 'This key is revoked.'))]);
    for (var i = 0; i < 2; i++) {
      await expectLater(
          client.sendPosition(fix()),
          throwsA(isA<RefusedException>()
              .having((e) => e.reason, 'reason', 'key_revoked')
              .having((e) => e.status, 'status', 403)));
    }
    final status = client.linkStatus;
    expect(status.state, LinkState.keyRevoked);
    expect(link.opens, 1, reason: 'the link works, the key does not: no rebind');
    expect(states, [LinkState.connected, LinkState.keyRevoked]);
    link.set([const Reply()]);
    final back = await client.sendPosition(fix());
    expect(back.link?.state, LinkState.connected);
  });

  test('link_s15_repeated_platform_signal', () async {
    await connect();
    // The first report of a network is recorded, even during the grace.
    client.notifyNetworkChanged(network: 'mobile');
    clock.advance(3.1);
    link.set([const Silent()]);
    await quiet(3);
    expect(link.opens, 2);
    // The same network reported again, after the grace, changes nothing: the backoff holds.
    clock.advance(1);
    client.notifyNetworkChanged(network: 'mobile');
    await client.sendPosition(fix());
    expect(link.opens, 2, reason: 'a repeated signal for the same network does not rebind');
    // Another network does.
    client.notifyNetworkChanged(network: 'wifi');
    await client.sendPosition(fix());
    expect(link.opens, 3, reason: 'a new network rebinds at the next send');
    // Without an identity, every signal counts, as before.
    clock.advance(1);
    client.notifyNetworkChanged();
    await client.sendPosition(fix());
    expect(link.opens, 4);
  });

  test('before the first reply the state stays connecting, then lost', () async {
    // The silence counts from the first send, which itself has none.
    link.set([const Silent()]);
    final r1 = await client.sendPosition(fix());
    expect(r1.link?.state, LinkState.connecting);
    clock.advance(2.5);
    final r2 = await client.sendPosition(fix());
    expect(r2.link?.state, LinkState.connecting, reason: 'never degraded before the first reply');
    clock.advance(2.5);
    final r3 = await client.sendPosition(fix());
    expect(r3.link?.state, LinkState.lost);
    expect(states, [LinkState.lost]);
  });

  test('the platform errors are classified', () {
    String kind(Object e) => UdpTransportFailure.classify(e).kind;
    expect(kind(const SocketException('Send failed', osError: OSError('Network is unreachable', 51))), 'offline');
    expect(kind(const SocketException('sendto failed: ENETUNREACH (Network is unreachable)')), 'offline');
    expect(kind(const SocketException('Send failed', osError: OSError('Operation not permitted', 1))), 'offline');
    expect(kind(const SocketException('Failed host lookup: udp.safesky-network.com')), 'offline');
    expect(kind(TimeoutException('lookup')), 'offline');
    expect(kind(const SocketException('Send failed', osError: OSError('Bad file descriptor', 9))), 'deadSocket');
    expect(kind(const SocketException('Socket has been closed')), 'deadSocket');
    expect(kind(const SocketException('Send failed', osError: OSError('Permission denied', 13))), 'other');
    expect(kind(const SocketException('Address already in use', osError: OSError('', 48))), 'other');
  });
}
