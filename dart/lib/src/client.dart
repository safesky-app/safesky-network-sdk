/// The SafeSky Network API client (API specification 4.7 and 4.8).
///
/// Two calls cover most integrations:
///
/// * [SafeSkyNetworkClient.sendPosition] sends the position of one aircraft and returns the traffic around it,
///   over UDP (binary by default) or HTTPS;
/// * [SafeSkyNetworkClient.getTraffic] returns the traffic around a point, over HTTPS.
///
/// Signing, retries, waiting when the API asks for it, putting together UDP replies cut into several datagrams,
/// the one second cadence per aircraft and the supervision of the UDP link in flight are handled here, so an
/// integration built on this client behaves as the technical check expects and keeps working on an unstable
/// cellular link.
library;

import 'dart:async';
import 'dart:collection';
import 'dart:convert';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'codec.dart' as codec;
import 'errors.dart';
import 'link.dart';
import 'models.dart';
import 'signing.dart' as signing;

/// The version of this library.
const String version = '0.3.0';

/// The User-Agent header of every HTTPS call.
const String userAgent = 'safesky-network-dart/$version';

const int _maxBatch = 500;

/// The ids one traffic query may leave out (API: `GET /v1/traffic`, `id`).
const int maxTrafficIds = 50;
const int _gzipAboveBytes = 1024;

/// The X-SS-Date format: ISO 8601 UTC with milliseconds, for example 2026-11-15T12:00:00.000Z.
String isoDate(DateTime time) {
  final t = time.toUtc();
  String two(int v) => v.toString().padLeft(2, '0');
  return '${t.year.toString().padLeft(4, '0')}-${two(t.month)}-${two(t.day)}T${two(t.hour)}:${two(t.minute)}:'
      '${two(t.second)}.${t.millisecond.toString().padLeft(3, '0')}Z';
}

final Random _secure = Random.secure();

/// A random UUID, version 4: a new nonce for every attempt.
String uuid4() {
  final b = List<int>.generate(16, (_) => _secure.nextInt(256));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  final h = b.map((x) => x.toRadixString(16).padLeft(2, '0')).join();
  return '${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}';
}

/// One query value, percent encoded except for the characters the API's examples keep as they are.
String _quote(String value) {
  final out = StringBuffer();
  for (final b in utf8.encode(value)) {
    final keep = (b >= 0x30 && b <= 0x39) ||
        (b >= 0x41 && b <= 0x5a) ||
        (b >= 0x61 && b <= 0x7a) ||
        b == 0x2d ||
        b == 0x2e ||
        b == 0x5f ||
        b == 0x7e ||
        b == 0x2c; // - . _ ~ ,
    out.write(keep ? String.fromCharCode(b) : '%${b.toRadixString(16).toUpperCase().padLeft(2, '0')}');
  }
  return out.toString();
}

String _query(Map<String, Object?> params) => [
      for (final e in params.entries)
        if (e.value != null) '${e.key}=${_quote(e.value.toString())}'
    ].join('&');

/// The `id` query value: your own aircraft's ids joined with commas, or null when there are none.
String? _ids(List<String>? ids) {
  if (ids == null || ids.isEmpty) return null;
  if (ids.length > maxTrafficIds) {
    throw ArgumentError('ids: at most $maxTrafficIds ids in one traffic query');
  }
  for (final id in ids) {
    if (id.isEmpty || id.length > 20 || id.codeUnits.any((c) => c < 0x21 || c > 0x7e || c == 0x2c)) {
      throw ArgumentError('ids: each id is 1 to 20 printable ASCII characters without spaces or commas');
    }
  }
  return ids.join(',');
}

/// The shared link scenarios inject the monotonic clock, the transport and the backoff jitter here. Tests only:
/// this function is not exported by the package.
void useTestHooks(
  SafeSkyNetworkClient client, {
  required Duration Function() clock,
  required UdpTransport Function(UdpAddress address) transportFactory,
  required Duration Function(Duration upTo) jitter,
}) {
  client._now = clock;
  client._transportFactory = transportFactory;
  client._jitter = jitter;
}

/// A client for one API key.
///
/// The key comes from the SafeSky Community Portal: `ssn_test_` (sandbox) or `ssn_live_` (the live Network).
/// The prefix picks the addresses. Call [close] when you are done, to release the UDP socket and the HTTPS
/// connections.
class SafeSkyNetworkClient {
  final String _key;

  /// The key identifier, the only part of the key that travels.
  final String kid;

  /// The HTTPS address, without a trailing slash.
  final String baseUrl;

  /// The UDP address.
  final UdpAddress udpAddress;

  /// The transport [sendPosition] uses unless a call says otherwise.
  final Transport transport;

  /// The layout of UDP datagrams.
  final UdpLayout udpLayout;

  /// How long to wait for an HTTPS answer.
  final Duration timeout;

  /// How long to wait for the UDP replies.
  final Duration udpReplyTimeout;

  /// Retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error.
  final int maxRetries;

  /// The time between two positions of the same aircraft. Faster positions are not sent.
  final Duration minInterval;

  /// The parameters of link supervision (specification 4.8).
  final LinkSupervisionOptions linkSupervision;

  final Uint8List _httpKey;
  final HttpClient _http;
  final Stopwatch _stopwatch = Stopwatch()..start();
  final Random _random = Random();
  final Map<String, _LastSent> _lastSent = {};

  UdpTransport? _udp;
  Future<void> _udpTail = Future.value();
  final Map<String, int> _waiting = {};
  int _tickets = 0;
  bool _closed = false;

  late final LinkSupervisor _link = LinkSupervisor(linkSupervision);
  LinkObserver _observer = const LinkObserver();

  // Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
  late Duration Function() _now = () => _stopwatch.elapsed;
  UdpTransport Function(UdpAddress address) _transportFactory = DatagramTransport.new;
  late Duration Function(Duration upTo) _jitter =
      (upTo) => Duration(microseconds: (_random.nextDouble() * upTo.inMicroseconds).round());

  /// Creates a client.
  ///
  /// [transport]: [Transport.udp] (default, for devices in the air) or [Transport.https] (for servers).
  /// [udpLayout]: [UdpLayout.binary] (default, the smallest datagram) or [UdpLayout.text] (readable, for
  /// debugging). [baseUrl] overrides the HTTPS address, for example `http://localhost:8090` for a local API,
  /// and [udpAddress] the UDP one. [linkSupervision] holds the parameters of link supervision; the defaults are
  /// those of the specification.
  SafeSkyNetworkClient(
    String apiKey, {
    this.transport = Transport.udp,
    this.udpLayout = UdpLayout.binary,
    String? baseUrl,
    UdpAddress? udpAddress,
    this.timeout = const Duration(seconds: 10),
    this.udpReplyTimeout = const Duration(milliseconds: 1500),
    this.maxRetries = 3,
    this.minInterval = const Duration(seconds: 1),
    this.linkSupervision = const LinkSupervisionOptions(),
  })  : _key = _checkedKey(apiKey),
        kid = signing.deriveKid(apiKey),
        baseUrl = _trimSlash(baseUrl ?? _addresses(apiKey).baseUrl),
        udpAddress = udpAddress ?? _addresses(apiKey).udp,
        _httpKey = signing.deriveKey(apiKey, signing.infoHttp),
        _http = HttpClient() {
    _http
      ..connectionTimeout = timeout
      ..autoUncompress = false
      ..userAgent = userAgent;
  }

  static String _checkedKey(String apiKey) {
    if (!apiKey.startsWith('ssn_test_') && !apiKey.startsWith('ssn_live_')) {
      throw ArgumentError('apiKey: a SafeSky Network API key starts with ssn_test_ or ssn_live_');
    }
    return apiKey;
  }

  static NetworkAddresses _addresses(String apiKey) => apiKey.startsWith('ssn_test_') ? sandbox : production;

  static String _trimSlash(String url) {
    var u = url;
    while (u.endsWith('/')) {
      u = u.substring(0, u.length - 1);
    }
    return u;
  }

  // ------------------------------------------------------------ public calls

  /// Sends one position and returns the traffic around it.
  ///
  /// Over UDP, no answer is not an error: `accepted` is then null, `link` says how the link is doing, and the
  /// next position simply follows. A refusal throws a [RefusedException] on both transports. [radius] and
  /// [altitudeDelta] (metres) tune the traffic returned over HTTPS.
  Future<SendResult> sendPosition(Position position, {Transport? transport, int? radius, int? altitudeDelta}) async {
    _checkOpen();
    final p = position.stamped()..validate();
    final via = transport ?? this.transport;
    final skipped = _skip(p);
    if (skipped != null) {
      return SendResult(
          accepted: null,
          traffic: skipped.traffic,
          advisories: skipped.advisories,
          transport: via,
          skipped: true,
          link: via == Transport.udp ? linkStatus : null);
    }
    final SendResult result;
    if (via == Transport.udp) {
      result = await _sendUdp(p);
    } else {
      final answer = await _request(
          'POST', '/v1/positions', _query({'radius': radius, 'altitude_delta': altitudeDelta}), p.toJson());
      final split = _trafficAndAdvisories(answer);
      result = SendResult(
        accepted: answer['accepted'] == true,
        traffic: split.traffic,
        advisories: split.advisories,
        transport: Transport.https,
      );
    }
    if (!result.skipped) _lastSent[p.id] = _LastSent(_now(), p.lastUpdate!, result.traffic, result.advisories);
    return result;
  }

  /// Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500. One
  /// refused position never fails the others: it is listed in `refused` with its index in [positions].
  Future<BatchResult> sendPositions(Iterable<Position> positions) async {
    _checkOpen();
    final stamped = [for (final p in positions) p.stamped()];
    for (final p in stamped) {
      p.validate();
    }
    var accepted = 0;
    final refused = <RefusedPosition>[];
    for (var start = 0; start < stamped.length; start += _maxBatch) {
      final chunk = stamped.sublist(start, min(start + _maxBatch, stamped.length));
      final answer = await _request('POST', '/v1/positions', '', [for (final p in chunk) p.toJson()]);
      accepted += (answer['accepted_count'] as num?)?.toInt() ?? 0;
      for (final r in (answer['refused'] as List<Object?>?) ?? const []) {
        refused.add(RefusedPosition.fromJson(r as Map<String, Object?>, start));
      }
    }
    return BatchResult(acceptedCount: accepted, refused: refused);
  }

  /// The traffic around a point, [radius] in metres (the API applies its default and maximum).
  ///
  /// [ids] are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at
  /// most): they stay out of the answer, as in the reply to a position.
  Future<TrafficResult> getTraffic(double latitude, double longitude,
      {int? radius, int? altitudeMin, int? altitudeMax, List<String>? ids}) {
    return _traffic(_query({
      'lat': latitude,
      'lng': longitude,
      'radius': radius,
      'altitude_min': altitudeMin,
      'altitude_max': altitudeMax,
      'id': _ids(ids),
    }));
  }

  /// The traffic in a bounding box (of any size); [ids] as in [getTraffic].
  Future<TrafficResult> getTrafficInBox(
      double minLatitude, double minLongitude, double maxLatitude, double maxLongitude,
      {int? altitudeMin, int? altitudeMax, List<String>? ids}) {
    final bbox = '$minLongitude,$minLatitude,$maxLongitude,$maxLatitude';
    return _traffic(_query({
      'bbox': bbox,
      'altitude_min': altitudeMin,
      'altitude_max': altitudeMax,
      'id': _ids(ids),
    }));
  }

  /// The API's public health answer. Needs no signature.
  Future<Map<String, Object?>> health() async {
    _checkOpen();
    const what = 'GET /v1/network/health';
    try {
      final req = await _http.getUrl(Uri.parse('$baseUrl/v1/network/health')).timeout(timeout);
      req.headers.set('Accept', 'application/json', preserveHeaderCase: true);
      req.headers.set('Accept-Encoding', 'gzip', preserveHeaderCase: true);
      final res = await req.close().timeout(timeout);
      final data = await _readAll(res).timeout(timeout);
      if (res.statusCode != 200) {
        throw TransportException('$what: HTTP ${res.statusCode}');
      }
      return _json(data, res.headers.value('content-encoding'));
    } on TransportException {
      rethrow;
    } catch (e) {
      if (_isNetworkError(e)) throw _transportError(what, e);
      rethrow;
    }
  }

  /// Releases the UDP socket and the HTTPS connections. The client cannot be used afterwards.
  void close() {
    if (_closed) return;
    _closed = true;
    _udp?.close();
    _udp = null;
    _http.close(force: true);
  }

  void _checkOpen() {
    if (_closed) throw StateError('the client is closed');
  }

  // ------------------------------------------------------------ the link

  /// The UDP link as the client sees it from the replies of the API (specification 4.8).
  LinkStatus get linkStatus => _link.status(_now());

  /// Registers what the app wants to hear: every change of [LinkState], and the rate limited offline warnings.
  /// Replaces the previous observer.
  void setLinkObserver(LinkObserver observer) {
    _observer = observer;
  }

  /// Tells the client that the network changed (a new cell, Wi-Fi to cellular, airplane mode off): the next
  /// send rebinds the socket first, whatever the backoff. Ignored during the startup grace.
  ///
  /// Call it from your connectivity plugin's stream in a Flutter app, when the result says a network is there
  /// (not when it says none). Pass [network], a value that identifies what the platform reported (for example
  /// the joined names of the `ConnectivityResult` values): the same network reported again is then ignored, so
  /// a stream that repeats itself does not rebind a working socket. Without [network] every call counts.
  void notifyNetworkChanged({String? network}) {
    _link.noteNetworkChanged(_now(), networkId: network);
  }

  // ------------------------------------------------------------ cadence

  /// The last traffic and advisories when this position must not be sent: same aircraft less than
  /// [minInterval] ago, or a fix that is not newer than the last one sent (the API would drop both).
  _LastSent? _skip(Position p) {
    final last = _lastSent[p.id];
    if (last == null) return null;
    if (_now() - last.sentAt < minInterval || p.lastUpdate! <= last.lastUpdate) {
      return last;
    }
    return null;
  }

  // ------------------------------------------------------------ HTTPS

  static List<TrafficItem> _items(Object? list) =>
      [for (final t in (list as List<Object?>?) ?? const []) TrafficItem.fromJson(t as Map<String, Object?>)];

  /// The aircraft and the advisories of an HTTPS answer. The API lists the advisories in `advisories`; an older
  /// server lists them among the aircraft, so `traffic` is split by transponder type whatever the shape, and
  /// the app sees one shape.
  static ({List<TrafficItem> traffic, List<TrafficItem> advisories}) _trafficAndAdvisories(
      Map<String, Object?> answer) {
    final split = splitAdvisories(_items(answer['traffic']));
    return (traffic: split.traffic, advisories: [..._items(answer['advisories']), ...split.advisories]);
  }

  Future<TrafficResult> _traffic(String query) async {
    _checkOpen();
    final answer = await _request('GET', '/v1/traffic', query, null);
    final split = _trafficAndAdvisories(answer);
    return TrafficResult(
      traffic: split.traffic,
      advisories: split.advisories,
      limits: (answer['limits'] as Map<String, Object?>?) ?? const {},
    );
  }

  /// The Host header as the HTTP client sends it: the port only when it is not the default one.
  static String _hostHeader(Uri uri) {
    final host = uri.host.contains(':') ? '[${uri.host}]' : uri.host;
    final defaultPort = uri.scheme == 'https' ? 443 : 80;
    return uri.port == defaultPort ? host : '$host:${uri.port}';
  }

  Future<Map<String, Object?>> _request(String method, String path, String query, Object? body) async {
    var raw = body == null ? Uint8List(0) : Uint8List.fromList(utf8.encode(jsonEncode(body)));
    final gzipped = raw.length > _gzipAboveBytes;
    if (gzipped) raw = Uint8List.fromList(gzip.encode(raw));
    final uri = Uri.parse('$baseUrl$path${query.isEmpty ? '' : '?$query'}');
    final host = _hostHeader(uri);
    var attempt = 0;
    while (true) {
      _checkOpen();
      // A new date and nonce for every attempt: a nonce is accepted once.
      final date = isoDate(DateTime.now());
      final nonce = uuid4();
      final canonical = signing.canonicalRequest(method, path, query, host, date, nonce, raw);
      final headers = <String, String>{
        'Authorization': signing.authorizationHeader(kid, signing.signHttp(_httpKey, canonical)),
        'X-SS-Date': date,
        'X-SS-Nonce': nonce,
        'X-SS-Alg': signing.algorithm,
        'Accept': 'application/json',
        'Accept-Encoding': 'gzip',
        if (body != null) 'Content-Type': 'application/json',
        if (gzipped) 'Content-Encoding': 'gzip',
      };
      int status;
      String phrase;
      Map<String, Object?> answer;
      String? retryAfterHeader;
      HttpClientRequest? req;
      try {
        req = await _http.openUrl(method, uri).timeout(timeout);
        final r = req;
        headers.forEach((name, value) => r.headers.set(name, value, preserveHeaderCase: true));
        if (method == 'POST') {
          r.contentLength = raw.length;
          r.add(raw);
        }
        final res = await r.close().timeout(timeout);
        final data = await _readAll(res).timeout(timeout);
        status = res.statusCode;
        phrase = res.reasonPhrase;
        retryAfterHeader = res.headers.value('retry-after');
        final encoding = res.headers.value('content-encoding');
        if (status >= 200 && status < 300) return _json(data, encoding);
        answer = _json(data, encoding, tolerate: true);
      } catch (e) {
        if (!_isNetworkError(e)) rethrow;
        req?.abort(e);
        // A certificate that cannot be verified will not verify on the next attempt either.
        if (_isCertificateError(e) || attempt >= maxRetries) throw _transportError('$method $path', e);
        await Future<void>.delayed(_backoff(attempt));
        attempt++;
        continue;
      }
      final refusal = Refusal(
        status: status,
        reason: answer['reason'] as String? ?? 'http_$status',
        field: answer['field'] as String?,
        message: answer['message'] as String? ?? phrase,
      );
      if (status == 429) {
        final retryAfter = _retryAfter(retryAfterHeader);
        if (attempt >= maxRetries) throw RateLimitedException(refusal, retryAfter);
        await Future<void>.delayed(retryAfter ?? _backoff(attempt));
      } else if (status == 502 || status == 503 || status == 504) {
        // The API or a proxy in front of it is unavailable for a moment.
        if (attempt >= maxRetries) {
          throw TransportException('$method $path: HTTP $status ${refusal.reason}, after $maxRetries retries');
        }
        await Future<void>.delayed(_backoff(attempt));
      } else {
        // Other refusals are final: retrying the same message would be refused again.
        throw RefusedException(refusal);
      }
      attempt++;
    }
  }

  static Future<Uint8List> _readAll(HttpClientResponse res) async {
    final out = BytesBuilder(copy: false);
    await for (final chunk in res) {
      out.add(chunk);
    }
    return out.takeBytes();
  }

  static Map<String, Object?> _json(List<int> data, String? encoding, {bool tolerate = false}) {
    try {
      var bytes = data;
      if (encoding != null && encoding.toLowerCase().contains('gzip') && bytes.isNotEmpty) {
        bytes = gzip.decode(bytes);
      }
      if (bytes.isEmpty) return {};
      final decoded = jsonDecode(utf8.decode(bytes));
      if (decoded is Map<String, Object?>) return decoded;
      if (tolerate) return {};
      throw const FormatException('the API answered JSON that is not an object');
    } on FormatException {
      if (tolerate) return {};
      rethrow;
    }
  }

  static Duration? _retryAfter(String? value) {
    if (value == null) return null;
    final seconds = double.tryParse(value.trim());
    if (seconds == null || seconds.isNaN) return null;
    return Duration(milliseconds: (seconds.clamp(0.0, 300.0) * 1000).round());
  }

  /// 1, 2, 4 seconds and so on, with jitter so that many devices do not retry together.
  Duration _backoff(int attempt) {
    final seconds = min(pow(2, attempt).toDouble(), 30.0) * (0.5 + _random.nextDouble() / 2);
    return Duration(microseconds: (seconds * 1e6).round());
  }

  static bool _isNetworkError(Object e) =>
      e is SocketException || e is HttpException || e is TimeoutException || e is TlsException;

  static bool _isCertificateError(Object e) =>
      (e is HandshakeException && '$e'.toUpperCase().contains('CERTIFICATE_VERIFY_FAILED')) ||
      e is CertificateException;

  static TransportException _transportError(String what, Object e) {
    if (_isCertificateError(e)) {
      return TransportException('$what: the certificate of the API could not be verified ($e). Check the date '
          'and time of the device first. On an old Android version the system may lack the root certificate, and '
          'a network that inspects TLS (a company proxy, some public hotspots) replaces it: trust its certificate '
          'with a SecurityContext, or use another network.');
    }
    return TransportException('$what: $e');
  }

  // ------------------------------------------------------------ UDP

  /// Runs [task] after every UDP exchange already started: one datagram and its replies at a time.
  Future<T> _serialised<T>(Future<T> Function() task) {
    final result = _udpTail.then((_) => task());
    _udpTail = result.then((_) {}, onError: (_) {});
    return result;
  }

  /// One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
  /// aircraft replaces it (the older returns `skipped`), so positions never pile up behind a slow link.
  Future<SendResult> _sendUdp(Position p) {
    final datagram = udpLayout == UdpLayout.binary ? codec.binaryDatagram(_key, p) : codec.textDatagram(_key, p);
    final ticket = ++_tickets;
    _waiting[p.id] = ticket;
    return _serialised(() async {
      if (_waiting[p.id] != ticket) {
        final last = _lastSent[p.id];
        return SendResult(
            accepted: null,
            traffic: last?.traffic ?? const [],
            advisories: last?.advisories ?? const [],
            transport: Transport.udp,
            skipped: true,
            link: linkStatus);
      }
      _waiting.remove(p.id);
      _checkOpen();
      _link.noteSend(_now());
      // A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
      if (_link.rebindDue(_now()) && !await _rebind()) return _unanswered();
      final t = await _openIfNeeded();
      if (t == null) return _unanswered();
      try {
        t.drain();
        await t.send(datagram);
      } catch (e) {
        final failure = UdpTransportFailure.classify(e);
        if (failure.isOffline) {
          _warn(failure.message);
          return _unanswered();
        }
        if (failure.isDeadSocket) {
          // The socket itself is gone (the system closed it): a fresh one at once, outside the backoff. This
          // send counts as unanswered; the next one goes out on the new socket.
          _warn(failure.message);
          await _replaceTransport();
          return _unanswered(recover: false);
        }
        throw TransportException('UDP $udpAddress: ${failure.message}');
      }
      final replies = SplayTreeMap<int, codec.Reply>();
      int? total;
      final deadline = _now() + udpReplyTimeout;
      while (total == null || replies.length < total) {
        final remaining = deadline - _now();
        if (remaining <= Duration.zero || _closed) break;
        final data = await t.next(remaining);
        if (data == null) break;
        final codec.Reply reply;
        try {
          reply = codec.decodeReply(data);
        } on Object catch (e) {
          if (e is FormatException || e is RangeError || e is TypeError || e is ArgumentError) {
            continue; // not a reply
          }
          rethrow;
        }
        final refusal = reply.refusal;
        if (refusal != null) {
          // A refusal is a reply: the link works. A revoked key is told apart for the app.
          _changed(_link.noteReply(_now(), keyRevoked: refusal.reason == 'key_revoked'));
          throw RefusedException(refusal);
        }
        replies[reply.index] = reply;
        total = reply.total;
      }
      if (replies.isEmpty) return _unanswered();
      _changed(_link.noteReply(_now()));
      // The datagrams carry the advisories among the aircraft: the app sees them apart, as over HTTPS.
      final split = splitAdvisories([for (final r in replies.values) ...r.items]);
      return SendResult(
        accepted: true,
        traffic: split.traffic,
        advisories: split.advisories,
        transport: Transport.udp,
        link: linkStatus,
      );
    });
  }

  /// The outcome of a send that got no reply: counted, never an error. When this unanswered send is the one
  /// that makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so the
  /// next position goes out on a fresh one without waiting for another send.
  Future<SendResult> _unanswered({bool recover = true}) async {
    _changed(_link.noteUnanswered(_now()));
    if (recover && _link.rebindDue(_now())) await _rebind();
    return SendResult(accepted: null, traffic: const [], transport: Transport.udp, link: linkStatus);
  }

  /// A rebind decided by the supervisor: counted for the backoff, then the flow is replaced.
  Future<bool> _rebind() async {
    _link.noteRebind(_now(), _jitter(linkSupervision.rebindJitter));
    return _replaceTransport();
  }

  /// Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new.
  Future<bool> _replaceTransport() async {
    _udp?.close();
    _udp = null;
    return await _openIfNeeded() != null;
  }

  /// The current flow, or a new one when there is none or it broke. An open that fails or overruns the rebind
  /// limit leaves no flow: the send counts as unanswered and the next attempt follows the backoff.
  Future<UdpTransport?> _openIfNeeded() async {
    final current = _udp;
    if (current != null && !current.isBroken) return current;
    current?.close();
    _udp = null;
    final fresh = _transportFactory(udpAddress);
    try {
      await fresh.open().timeout(linkSupervision.rebindTimeout);
    } on TimeoutException {
      fresh.close(); // a socket that opens after the limit is closed by the transport, never leaked
      _warn('UDP: no network path to the API after ${linkSupervision.rebindTimeout.inMilliseconds / 1000} s');
      return null;
    } catch (e) {
      fresh.close();
      _warn(UdpTransportFailure.classify(e).message);
      return null;
    }
    if (_closed) {
      fresh.close();
      return null;
    }
    _udp = fresh;
    return fresh;
  }

  void _changed(LinkState? state) {
    if (state != null) _observer.stateChanged?.call(state);
  }

  void _warn(String message) {
    if (_link.shouldWarn(_now())) _observer.warning?.call(message);
  }
}

class _LastSent {
  final Duration sentAt;
  final int lastUpdate;
  final List<TrafficItem> traffic;
  final List<TrafficItem> advisories;

  _LastSent(this.sentAt, this.lastUpdate, this.traffic, this.advisories);
}
