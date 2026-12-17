// The client against local stand ins that verify signatures as the API does.

import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:safesky_network/safesky_network.dart';
import 'package:safesky_network/src/codec.dart' as codec;
import 'package:safesky_network/src/signing.dart' as signing;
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

// An advisory as a UDP reply carries it: among the items, told apart by its transponder type, with its radius
// only (no remarks, no area).
const advisoryItem = TrafficItem(
    id: 'SA0123456789',
    latitude: 50.84,
    longitude: 4.35,
    altitude: 120,
    lastUpdate: 1763200000,
    groundSpeed: null,
    course: null,
    aircraftType: 'UAV',
    status: 'AIRBORNE',
    callSign: 'Bridge inspection',
    transponderType: 'ADVISORY',
    distance: 900,
    advisory: Advisory(radius: 450));
const area = {
  'type': 'Polygon',
  'coordinates': [
    [
      [4.35, 50.84],
      [4.36, 50.84],
      [4.36, 50.85],
      [4.35, 50.84]
    ]
  ]
};
// The same advisory as the HTTPS answer carries it, with its `advisory` object (specification 4.9).
final advisoryJson = {
  ...advisoryItem.toJson(),
  'advisory': {'radius': 450, 'remarks': 'Inspection of the bridge, 2 drones', 'area': area},
};

Position position([String ident = 'unit-1', String aircraftType = 'MOTORPLANE']) => Position(
    id: ident,
    latitude: 50.6943,
    longitude: 4.3907,
    altitude: 450,
    groundSpeed: 42,
    course: 270,
    aircraftType: aircraftType);

class Answer {
  final int status;
  final Map<String, String> headers;
  final Object? Function(Object? body) body;

  Answer(this.status, Object? body, [this.headers = const {}]) : body = ((_) => body);

  Answer.computed(this.status, this.body, [this.headers = const {}]);
}

class Seen {
  final String method, path, query;
  final bool gzipped;
  final Object? json;

  Seen(this.method, this.path, this.query, this.gzipped, this.json);
}

/// Verifies SS-HMAC like the server, then answers from the scenario of the test.
class FakeApi {
  late HttpServer server;
  List<Answer> scenario = [];
  final List<Seen> seen = [];
  final Set<String> nonces = {};

  String get baseUrl => 'http://127.0.0.1:${server.port}';

  Future<void> start() async {
    server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    server.listen(_handle);
  }

  Future<void> _handle(HttpRequest request) async {
    final builder = BytesBuilder();
    await for (final chunk in request) {
      builder.add(chunk);
    }
    final body = builder.takeBytes();
    final h = request.headers;
    final canonical = signing.canonicalRequest(request.method, request.uri.path, request.uri.query, h.value('host')!,
        h.value('x-ss-date') ?? '', h.value('x-ss-nonce') ?? '', body);
    final expected = signing.signHttp(signing.deriveKey(key, signing.infoHttp), canonical);
    final authorization = h.value('authorization') ?? '';
    final nonce = h.value('x-ss-nonce') ?? '';
    final ok = authorization.contains('Signature=$expected') &&
        authorization.contains('Credential=${signing.deriveKid(key)}/v1') &&
        h.value('x-ss-alg') == 'SS-HMAC-SHA256-V1' &&
        RegExp(r'^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$').hasMatch(h.value('x-ss-date') ?? '') &&
        h.value('user-agent') == 'safesky-network-dart/0.3.0' &&
        !nonces.contains(nonce);
    nonces.add(nonce);
    final gzipped = h.value('content-encoding') == 'gzip';
    final decoded = gzipped ? gzip.decode(body) : body;
    final json = decoded.isEmpty ? null : jsonDecode(utf8.decode(decoded));
    seen.add(Seen(request.method, request.uri.path, request.uri.query, gzipped, json));
    final Answer answer;
    if (!ok) {
      answer = Answer(401, {'reason': 'signature', 'field': null, 'message': 'bad signature'});
    } else {
      answer = scenario[seen.length - 1 < scenario.length - 1 ? seen.length - 1 : scenario.length - 1];
    }
    List<int> data = utf8.encode(jsonEncode(answer.body(json)));
    final res = request.response..statusCode = answer.status;
    answer.headers.forEach(res.headers.set);
    res.headers.contentType = ContentType.json;
    // Compressed answers, as the API sends them to a client that accepts gzip.
    if ((h.value('accept-encoding') ?? '').contains('gzip')) {
      data = gzip.encode(data);
      res.headers.set('content-encoding', 'gzip');
    }
    res.contentLength = data.length;
    res.add(data);
    await res.close();
  }
}

/// Verifies the UDP signature and replies with two datagrams, as the API cuts long replies.
class FakeUdp {
  late RawDatagramSocket socket;
  final List<Uint8List> received = [];
  String mode = 'reply';
  final udpKey = signing.deriveKey(key, signing.infoUdp);

  int get port => socket.port;

  Future<void> start() async {
    socket = await RawDatagramSocket.bind(InternetAddress.loopbackIPv4, 0);
    socket.listen((event) {
      if (event != RawSocketEvent.read) return;
      Datagram? d;
      while ((d = socket.receive()) != null) {
        _handle(d!);
      }
    });
  }

  bool _same(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i] != b[i]) return false;
    }
    return true;
  }

  void _handle(Datagram d) {
    final data = d.data;
    received.add(data);
    if (mode == 'silent') return;
    if (ascii.decode(data.sublist(0, 4)) == 'SSN2') {
      final payload = data.sublist(36), signature = data.sublist(20, 36);
      if (!_same(signing.signUdp(udpKey, payload), signature)) return;
      if (!_same(data.sublist(4, 20), signing.kidBytes(key))) return;
      if (mode == 'refuse') {
        socket.send(
            codec
                .encodeBinaryRefusal(const Refusal(status: 422, reason: 'units', field: 'altitude', message: 'metres')),
            d.address,
            d.port);
        return;
      }
      if (mode == 'advisory') {
        // An advisory among the aircraft, in the second datagram, as the API cuts long replies.
        socket.send(codec.encodeBinaryReply(1, 2, [other]), d.address, d.port);
        socket.send(codec.encodeBinaryReply(2, 2, [advisoryItem, other]), d.address, d.port);
        return;
      }
      for (final i in [1, 2]) {
        socket.send(codec.encodeBinaryReply(i, 2, [other]), d.address, d.port);
      }
    } else {
      final newline = data.indexOf(0x0a);
      final head = ascii.decode(data.sublist(0, newline)).split(' ');
      final payload = data.sublist(newline + 1);
      if (head[1] != signing.deriveKid(key)) return;
      if (signing.b64url(signing.signUdp(udpKey, payload)) != head[2]) return;
      final row = [
        other.id,
        other.latitude,
        other.longitude,
        other.altitude,
        other.lastUpdate,
        30,
        90,
        1,
        'A',
        null,
        null,
        null,
        1500
      ];
      socket.send(utf8.encode('SSN1 OK 1/1\n${jsonEncode([row])}'), d.address, d.port);
    }
  }
}

void main() {
  final api = FakeApi();
  final udp = FakeUdp();
  late SafeSkyNetworkClient client;

  setUpAll(() async {
    await api.start();
    await udp.start();
  });

  tearDownAll(() async {
    await api.server.close(force: true);
    udp.socket.close();
  });

  setUp(() {
    api.seen.clear();
    api.scenario = [
      Answer(200, {
        'accepted': true,
        'traffic': [other.toJson()]
      })
    ];
    udp.mode = 'reply';
    udp.received.clear();
    client = SafeSkyNetworkClient(key,
        baseUrl: api.baseUrl,
        udpAddress: UdpAddress('127.0.0.1', udp.port),
        udpReplyTimeout: const Duration(milliseconds: 500),
        minInterval: const Duration(milliseconds: 200));
  });

  tearDown(() => client.close());

  test('key prefix picks the addresses', () {
    final test = SafeSkyNetworkClient(key);
    final live = SafeSkyNetworkClient('ssn_live_x');
    expect(test.baseUrl, 'https://sandbox-api.safesky-network.com');
    expect(test.udpAddress, const UdpAddress('sandbox-udp.safesky-network.com', 52100));
    expect(live.baseUrl, 'https://api.safesky-network.com');
    expect(live.udpAddress, const UdpAddress('udp.safesky-network.com', 52100));
    test.close();
    live.close();
    expect(() => SafeSkyNetworkClient('sk_live_enterprise'), throwsArgumentError);
  });

  test('HTTPS position is signed and returns traffic', () async {
    final result = await client.sendPosition(position(), transport: Transport.https, radius: 5000);
    expect(result.accepted, isTrue);
    expect(result.transport, Transport.https);
    expect(result.traffic.first.id, 'SN0123456789');
    expect(result.traffic.first.distance, 1500);
    expect(api.seen.first.query, 'radius=5000');
    final body = api.seen.first.json as Map<String, Object?>;
    expect(body['aircraft_type'], 'MOTORPLANE');
    expect(body['last_update'], isA<int>());
    expect(body['altitude'], 450);
  });

  test('a refusal throws with its reason and is not retried', () async {
    api.scenario = [
      Answer(422, {'reason': 'units', 'field': 'altitude', 'message': 'metres AMSL'})
    ];
    await expectLater(
        client.sendPosition(position(), transport: Transport.https),
        throwsA(isA<RefusedException>()
            .having((e) => e.reason, 'reason', 'units')
            .having((e) => e.status, 'status', 422)
            .having((e) => e.field, 'field', 'altitude')
            .having((e) => e.message, 'message', 'metres AMSL')));
    expect(api.seen.length, 1);
  });

  test('429 waits as asked then succeeds with a new nonce', () async {
    api.scenario = [
      Answer(429, {'reason': 'rate', 'field': null, 'message': 'slow down'}, {'Retry-After': '1'}),
      Answer(200, {
        'traffic': [],
        'limits': {'max_radius': 50000}
      }),
    ];
    final watch = Stopwatch()..start();
    final result = await client.getTraffic(50.69, 4.39, radius: 3000);
    expect(watch.elapsedMilliseconds, greaterThanOrEqualTo(1000));
    expect(api.seen.length, 2); // the second was accepted, so its nonce was new and its signature valid
    expect(result.limits['max_radius'], 50000);
    expect(api.seen.first.query, 'lat=50.69&lng=4.39&radius=3000');
  });

  test('429 that persists throws rate limited', () async {
    api.scenario = [
      Answer(429, {'reason': 'rate', 'field': null, 'message': 'slow down'}, {'Retry-After': '0'})
    ];
    await expectLater(client.getTraffic(50.69, 4.39),
        throwsA(isA<RateLimitedException>().having((e) => e.retryAfter, 'retryAfter', Duration.zero)));
    expect(api.seen.length, client.maxRetries + 1);
  });

  test('503 is retried with backoff', () async {
    api.scenario = [
      Answer(503, {'reason': 'unavailable', 'field': null, 'message': 'try again'}),
      Answer(200, {
        'traffic': [other.toJson()],
        'limits': {}
      }),
    ];
    final result = await client.getTraffic(50.69, 4.39);
    expect(api.seen.length, 2);
    expect(result.traffic.single, other);
  });

  test('502, 503 and 504 that persist throw a transport error', () async {
    api.scenario = [
      Answer(504, {'reason': 'gateway', 'field': null, 'message': 'try again'}),
    ];
    final once = SafeSkyNetworkClient(key, baseUrl: api.baseUrl, maxRetries: 1);
    try {
      await expectLater(once.getTraffic(50.69, 4.39), throwsA(isA<TransportException>()));
    } finally {
      once.close();
    }
    expect(api.seen.length, 2);
  });

  test('HTTPS advisories come apart with their area', () async {
    api.scenario = [
      Answer(200, {
        'accepted': true,
        'traffic': [other.toJson()],
        'advisories': [advisoryJson]
      }),
      Answer(200, {
        'traffic': [other.toJson()],
        'advisories': [advisoryJson],
        'limits': <String, Object?>{}
      }),
    ];
    final result = await client.sendPosition(position(), transport: Transport.https);
    expect(result.traffic.map((t) => t.id), ['SN0123456789']);
    expect(result.traffic.first.advisory, isNull);
    expect(result.advisories.map((a) => a.id), ['SA0123456789']);
    final advisory = result.advisories.first;
    expect(advisory.isAdvisory, isTrue);
    expect(advisory.aircraftType, 'UAV');
    expect(advisory.groundSpeed, isNull);
    expect(advisory.advisory, const Advisory(radius: 450, remarks: 'Inspection of the bridge, 2 drones', area: area));
    expect(advisory.advisory!.area!['type'], 'Polygon');
    final traffic = await client.getTraffic(50.69, 4.39, radius: 3000);
    expect(traffic.traffic.map((t) => t.id), ['SN0123456789']);
    expect(traffic.advisories.first.advisory!.radius, 450);
  });

  test('an older server mixing advisories into the traffic gives the same shape', () async {
    final mixed = {...advisoryJson, 'transponder_type': 'Advisory'}; // the type is compared whatever its case
    api.scenario = [
      Answer(200, {
        'accepted': true,
        'traffic': [mixed, other.toJson()]
      }),
      Answer(200, {
        'traffic': [other.toJson(), mixed],
        'limits': <String, Object?>{}
      }),
    ];
    final result = await client.sendPosition(position(), transport: Transport.https);
    expect(result.traffic.map((t) => t.id), ['SN0123456789']);
    expect(result.advisories.map((a) => a.id), ['SA0123456789']);
    expect(result.advisories.first.advisory!.radius, 450);
    final traffic = await client.getTraffic(50.69, 4.39, radius: 3000);
    expect(traffic.traffic.map((t) => t.id), ['SN0123456789']);
    expect(traffic.advisories.map((a) => a.id), ['SA0123456789']);
    expect(traffic.advisories.first.advisory!.remarks, 'Inspection of the bridge, 2 drones');
  });

  test('box query', () async {
    api.scenario = [
      Answer(200, {'traffic': [], 'limits': {}})
    ];
    await client.getTrafficInBox(50.6, 4.3, 50.9, 4.6);
    expect(api.seen.first.query, 'bbox=4.3,50.6,4.6,50.9');
  });

  test('own ids stay out of a traffic query', () async {
    api.scenario = [
      Answer(200, {'traffic': [], 'limits': {}}),
      Answer(200, {'traffic': [], 'limits': {}}),
    ];
    await client.getTraffic(50.69, 4.39, radius: 3000, ids: ['OO-ABC']);
    expect(api.seen[0].query, 'lat=50.69&lng=4.39&radius=3000&id=OO-ABC');
    await client.getTrafficInBox(50.6, 4.3, 50.9, 4.6, ids: ['OO-ABC', 'OO-DEF']);
    expect(api.seen[1].query, 'bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF');
    expect(() => client.getTraffic(50.69, 4.39, ids: List.generate(51, (i) => 'A$i')), throwsArgumentError);
    expect(() => client.getTraffic(50.69, 4.39, ids: ['has,comma']), throwsArgumentError);
    expect(api.seen.length, 2);
  });

  test('large batch is gzipped and split by 500', () async {
    api.scenario = [
      Answer.computed(200, (body) {
        final list = body as List<Object?>;
        return {
          'accepted': true,
          'accepted_count': list.length - 1,
          'refused': [
            {'index': 0, 'id': (list.first as Map)['id'], 'reason': 'cadence', 'field': null, 'message': ''}
          ]
        };
      })
    ];
    final result = await client.sendPositions([for (var i = 0; i < 620; i++) position('fleet-$i')]);
    expect(api.seen.map((s) => (s.json as List).length), [500, 120]);
    expect(api.seen.every((s) => s.gzipped), isTrue);
    expect(result.acceptedCount, 618);
    expect(result.refused.map((r) => r.index), [0, 500]);
    expect(result.refused.map((r) => r.id), ['fleet-0', 'fleet-500']);
  });

  test('UDP binary collects every reply datagram', () async {
    final result = await client.sendPosition(position());
    expect(result.accepted, isTrue);
    expect(result.transport, Transport.udp);
    expect(result.traffic.length, 2);
    expect(ascii.decode(udp.received.first.sublist(0, 4)), 'SSN2');
    expect(result.traffic.first.distance, 1500);
  });

  test('UDP text layout', () async {
    final text = SafeSkyNetworkClient(key,
        udpLayout: UdpLayout.text,
        udpAddress: UdpAddress('127.0.0.1', udp.port),
        udpReplyTimeout: const Duration(milliseconds: 500));
    try {
      final result = await text.sendPosition(position('text-1'));
      expect(result.accepted, isTrue);
      expect(result.traffic.first.aircraftType, 'GLIDER');
      expect(ascii.decode(udp.received.first.sublist(0, 5)), 'SSN1 ');
    } finally {
      text.close();
    }
  });

  test('UDP advisories come apart and are replayed for a skipped position', () async {
    udp.mode = 'advisory';
    final result = await client.sendPosition(position('adv-1'));
    expect(result.accepted, isTrue);
    expect(result.traffic.map((t) => t.id), ['SN0123456789', 'SN0123456789']);
    expect(result.advisories.map((a) => a.id), ['SA0123456789']);
    expect(result.advisories.first.transponderType, 'ADVISORY');
    expect(result.advisories.first.advisory, const Advisory(radius: 450)); // the radius only: no remarks, no area
    expect(result.advisories.first.distance, 900);
    final again = await client.sendPosition(position('adv-1'));
    expect(again.skipped, isTrue);
    expect(again.traffic, same(result.traffic));
    expect(again.advisories, same(result.advisories));
  });

  test('UDP silence is not an error', () async {
    udp.mode = 'silent';
    final result = await client.sendPosition(position('quiet-1'));
    expect(result.accepted, isNull);
    expect(result.traffic, isEmpty);
  });

  test('UDP refusal throws', () async {
    udp.mode = 'refuse';
    await expectLater(client.sendPosition(position('refused-1')),
        throwsA(isA<RefusedException>().having((e) => e.reason, 'reason', 'units')));
  });

  test('UDP sends one at a time, late replies are dropped', () async {
    final results = await Future.wait([client.sendPosition(position('a-1')), client.sendPosition(position('b-1'))]);
    expect(results.map((r) => r.traffic.length), [2, 2]);
    expect(udp.received.length, 2);
  });

  test('positions faster than the cadence are not sent', () async {
    final first = await client.sendPosition(position('fast-1'));
    final second = await client.sendPosition(position('fast-1'));
    expect(first.skipped, isFalse);
    expect(second.skipped, isTrue);
    expect(second.traffic, same(first.traffic));
    expect(udp.received.length, 1);
    await Future<void>.delayed(const Duration(milliseconds: 1050)); // last_update must move on by a second as well
    expect((await client.sendPosition(position('fast-1'))).skipped, isFalse);
  });

  test('types the API refuses are caught before sending', () async {
    position('drone-1', 'UAV').validate(); // a drone sends its position like any other aircraft
    for (final kind in ['MILITARY', 'STATIC_OBJECT', 'SLACKLINE']) {
      await expectLater(client.sendPosition(position('unit-1', kind)), throwsArgumentError);
    }
    expect(udp.received, isEmpty);
  });

  test('positions are validated before sending', () {
    expect(() => position('has space').validate(), throwsArgumentError);
    expect(() => position('x' * 21).validate(), throwsArgumentError);
    expect(
        () => const Position(
                id: 'a', latitude: 91, longitude: 0, altitude: 0, groundSpeed: 0, course: 0, aircraftType: 'GLIDER')
            .validate(),
        throwsArgumentError);
    expect(
        () => const Position(
            id: 'a',
            latitude: 0,
            longitude: 0,
            altitude: 0,
            groundSpeed: 0,
            course: 0,
            aircraftType: 'GLIDER',
            rfIds: ['1', '2', '3', '4']).validate(),
        throwsArgumentError);
    expect(
        () => const Position(
                id: 'a',
                latitude: 0,
                longitude: 0,
                altitude: 0,
                groundSpeed: 0,
                course: 0,
                aircraftType: 'GLIDER',
                callSign: 'Ça va')
            .validate(),
        throwsArgumentError);
  });

  test('a network error is retried then throws a transport error', () async {
    final closed = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
    final port = closed.port;
    await closed.close();
    final unreachable = SafeSkyNetworkClient(key, baseUrl: 'http://127.0.0.1:$port', maxRetries: 1);
    try {
      await expectLater(unreachable.getTraffic(50.69, 4.39), throwsA(isA<TransportException>()));
    } finally {
      unreachable.close();
    }
  });
}
