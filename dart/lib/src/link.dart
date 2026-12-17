/// Link supervision (API specification 4.8): keeps the UDP link alive in flight.
///
/// The only proof the link works is a reply from the server. Five seconds without a reply, noticed at an unanswered send, rebind the
/// socket (close, resolve the host again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
/// reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
/// counted. The app reads the state instead of catching a stream of errors.
///
/// [LinkSupervisor] is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
/// `sdk/README.md` run deterministically. The client owns one and drives it at every send.
library;

import 'dart:async';
import 'dart:collection';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'models.dart';

/// The state of the UDP link, as the client sees it from the replies of the API.
enum LinkState {
  /// No reply yet since the client started.
  connecting,

  /// The last send was answered.
  connected,

  /// Sends went unanswered, under five seconds of silence since the last reply.
  degraded,

  /// Five seconds without a reply; the client rebinds the socket with a backoff.
  lost,

  /// The API answered that the key is revoked or suspended: the link works, the key does not. Replace the key
  /// in the SafeSky Community Portal.
  keyRevoked,
}

/// The link as the client sees it: the state and the counters behind it.
class LinkStatus {
  final LinkState state;

  /// Consecutive sends without a reply.
  final int unansweredSends;

  /// Rebinds of the socket since the last reply.
  final int rebinds;

  /// Time since the last reply, null before the first one.
  final Duration? sinceLastReply;

  const LinkStatus(this.state, {this.unansweredSends = 0, this.rebinds = 0, this.sinceLastReply});

  @override
  String toString() => 'LinkStatus($state, unanswered: $unansweredSends, rebinds: $rebinds, '
      'sinceLastReply: $sinceLastReply)';
}

/// The parameters of link supervision. The defaults are those of the specification, identical in every library;
/// change them only with a reason (a device that needs a shorter reply wait, a test).
class LinkSupervisionOptions {
  /// Time without a reply (since the last reply or, before any reply, since the first send) after which an
  /// unanswered send makes the link lost and rebinds the socket.
  final Duration silenceBeforeRebind;

  /// Time between the first rebind and the next one; doubles up to [maxRebindInterval].
  final Duration minRebindInterval;

  /// Cap of the time between two rebinds.
  final Duration maxRebindInterval;

  /// Random time added to each interval, so that many devices do not rebind together.
  final Duration rebindJitter;

  /// How long a rebind (resolving the host and binding) may take before it counts as failed.
  final Duration rebindTimeout;

  /// Time after the first send during which [SafeSkyNetworkClient.notifyNetworkChanged] is ignored (phones
  /// emit a spurious connectivity event right after start).
  final Duration startupGrace;

  /// Time between two offline warnings.
  final Duration offlineWarningInterval;

  const LinkSupervisionOptions({
    this.silenceBeforeRebind = const Duration(seconds: 5),
    this.minRebindInterval = const Duration(seconds: 5),
    this.maxRebindInterval = const Duration(seconds: 30),
    this.rebindJitter = const Duration(seconds: 1),
    this.rebindTimeout = const Duration(seconds: 10),
    this.startupGrace = const Duration(seconds: 3),
    this.offlineWarningInterval = const Duration(seconds: 30),
  });
}

/// What the app wants to hear from the link: every state change, and the rate limited offline warnings. Both are
/// called on the event loop, from inside a send.
class LinkObserver {
  final void Function(LinkState state)? stateChanged;
  final void Function(String message)? warning;

  const LinkObserver({this.stateChanged, this.warning});
}

/// How a UDP transport failed, in the three classes of the specification.
class UdpTransportFailure implements Exception {
  /// `offline` (quiet, counts as unanswered), `deadSocket` (rebind at once) or `other` (raised to the caller).
  final String kind;
  final String message;

  const UdpTransportFailure.offline(this.message) : kind = 'offline';

  const UdpTransportFailure.deadSocket(this.message) : kind = 'deadSocket';

  const UdpTransportFailure.other(this.message) : kind = 'other';

  bool get isOffline => kind == 'offline';

  bool get isDeadSocket => kind == 'deadSocket';

  @override
  String toString() => message;

  static const List<String> _offline = [
    'network is unreachable', 'enetunreach', 'network is down', 'enetdown', 'no route to host', 'ehostunreach', //
    'host is down', 'ehostdown', 'assign requested address', 'eaddrnotavail', 'connection refused', 'econnrefused',
    'connection reset', 'econnreset', 'operation not permitted', 'eperm', 'timed out', 'etimedout', 'eagain',
    'resource temporarily unavailable', 'failed host lookup', 'no address associated', 'name or service not known',
  ];
  static const List<String> _dead = [
    'bad file descriptor', 'ebadf', 'socket is closed', 'socket closed', 'socket has been closed', 'not connected', //
    'enotconn', 'broken pipe', 'epipe', 'ecanceled', 'enotsock', 'not a socket',
  ];

  /// The three classes of the specification, from the platform's errors. The text of the message decides, with
  /// the errno codes that are the same on every platform (EPERM 1, EBADF 9, EPIPE 32) as a second check.
  static UdpTransportFailure classify(Object e) {
    if (e is UdpTransportFailure) return e;
    final text = 'UDP: $e';
    final lower = '$e'.toLowerCase();
    if (e is TimeoutException) return UdpTransportFailure.offline(text);
    if (e is SocketException) {
      final code = e.osError?.errorCode;
      if (code == 1) return UdpTransportFailure.offline(text);
      if (code == 9 || code == 32) return UdpTransportFailure.deadSocket(text);
    }
    if (_offline.any(lower.contains)) return UdpTransportFailure.offline(text);
    if (_dead.any(lower.contains)) return UdpTransportFailure.deadSocket(text);
    return UdpTransportFailure.other(text);
  }
}

/// One UDP flow to the API. [DatagramTransport] is the real one; tests inject a fake.
abstract class UdpTransport {
  /// Resolves the host and binds a socket on a new local port. Throws a [SocketException] or a
  /// [UdpTransportFailure].
  Future<void> open();

  /// Sends one datagram. Throws, classified by [UdpTransportFailure.classify].
  Future<void> send(Uint8List datagram);

  /// The next datagram received, or null when none came within [timeout] or the flow is broken.
  Future<Uint8List?> next(Duration timeout);

  /// Drops late replies to an earlier datagram.
  void drain();

  /// Whether the flow reported an error and must be replaced.
  bool get isBroken;

  void close();
}

/// The real transport: a [RawDatagramSocket] on an ephemeral port, the host resolved at [open].
class DatagramTransport implements UdpTransport {
  final UdpAddress address;
  RawDatagramSocket? _socket;
  InternetAddress? _target;
  StreamSubscription<RawSocketEvent>? _subscription;
  final Queue<Uint8List> _inbox = Queue();
  Completer<void>? _arrival;
  Object? _streamError;
  bool _broken = false;
  bool _closed = false;

  DatagramTransport(this.address);

  @override
  bool get isBroken => _broken;

  @override
  Future<void> open() async {
    // Resolved at every open: a rebind after a network change never reuses a stale address.
    final addresses = await InternetAddress.lookup(address.host);
    if (addresses.isEmpty) throw UdpTransportFailure.offline('UDP ${address.host}: no address');
    final target = addresses.first;
    final bindTo = target.type == InternetAddressType.IPv6 ? InternetAddress.anyIPv6 : InternetAddress.anyIPv4;
    final socket = await RawDatagramSocket.bind(bindTo, 0);
    if (_closed) {
      // Closed while opening (the rebind limit passed): never leaked.
      socket.close();
      throw const UdpTransportFailure.deadSocket('UDP: closed while opening');
    }
    _socket = socket;
    _target = target;
    _subscription = socket.listen((event) {
      if (event == RawSocketEvent.read) {
        Datagram? d;
        while ((d = socket.receive()) != null) {
          _inbox.add(d!.data);
        }
        _wake();
      } else if (event == RawSocketEvent.closed) {
        _broken = true;
        _wake();
      }
    }, onError: (Object e) {
      // dart:io reports some datagram send failures (ENETUNREACH on a Wi-Fi with no route) on the stream, not
      // as an exception of send(): kept for the next send to classify.
      _streamError = e;
      _wake();
    });
  }

  void _wake() {
    final arrival = _arrival;
    _arrival = null;
    arrival?.complete();
  }

  @override
  Future<void> send(Uint8List datagram) async {
    final s = _socket;
    if (s == null) throw const UdpTransportFailure.deadSocket('UDP: the socket is closed');
    final earlier = _streamError;
    _streamError = null;
    if (earlier != null) throw UdpTransportFailure.classify(earlier);
    var sent = s.send(datagram, _target!, address.port);
    for (var i = 0; sent == 0 && i < 10; i++) {
      await Future<void>.delayed(const Duration(milliseconds: 5));
      sent = s.send(datagram, _target!, address.port);
    }
    if (sent == 0) {
      throw const UdpTransportFailure.offline('UDP: the OS did not take the datagram (no network path)');
    }
  }

  @override
  Future<Uint8List?> next(Duration timeout) async {
    if (_inbox.isNotEmpty) return _inbox.removeFirst();
    if (_closed || _broken || _socket == null || timeout <= Duration.zero) return null;
    final arrival = _arrival ??= Completer<void>();
    await arrival.future.timeout(timeout, onTimeout: () {});
    return _inbox.isNotEmpty ? _inbox.removeFirst() : null;
  }

  @override
  void drain() {
    final s = _socket;
    if (s != null) {
      while (s.receive() != null) {}
    }
    _inbox.clear();
  }

  @override
  void close() {
    _closed = true;
    _subscription?.cancel();
    _subscription = null;
    _socket?.close();
    _socket = null;
    _wake();
  }
}

/// The state machine of link supervision. Times are a monotonic clock as elapsed [Duration]s.
class LinkSupervisor {
  final LinkSupervisionOptions options;
  LinkState state = LinkState.connecting;
  int unanswered = 0;
  int rebinds = 0;
  Duration? lastReplyAt;
  Duration? _nextRebindAt;
  Duration? _firstSendAt;
  bool _rebindRequested = false;
  Duration? _lastWarningAt;
  String? _lastNetworkId;

  LinkSupervisor(this.options);

  /// Marks a send about to go; the startup grace counts from the first one.
  void noteSend(Duration now) {
    _firstSendAt ??= now;
  }

  /// Whether the socket must be rebound now: a platform signal asked for it, or the link is lost and the backoff
  /// allows another attempt.
  bool rebindDue(Duration now) {
    if (_rebindRequested) return true;
    if (state != LinkState.lost) return false;
    final next = _nextRebindAt;
    return next == null || now >= next;
  }

  /// Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and so
  /// on, plus [jitter].
  void noteRebind(Duration now, Duration jitter) {
    _rebindRequested = false;
    rebinds += 1;
    var base = options.minRebindInterval * pow(2, rebinds - 1).toDouble();
    if (base > options.maxRebindInterval) base = options.maxRebindInterval;
    _nextRebindAt = now + base + jitter;
  }

  /// A reply came back: the link works. Returns the new state when it changed.
  LinkState? noteReply(Duration now, {bool keyRevoked = false}) {
    unanswered = 0;
    rebinds = 0;
    _nextRebindAt = null;
    _rebindRequested = false;
    lastReplyAt = now;
    return _transition(keyRevoked ? LinkState.keyRevoked : LinkState.connected);
  }

  /// A send got no reply (or could not leave). The silence is the time since the last reply or, before any reply,
  /// since the first send: at five seconds of it the link is lost. Returns the new state when it changed.
  LinkState? noteUnanswered(Duration now) {
    unanswered += 1;
    final since = lastReplyAt ?? _firstSendAt ?? now;
    if (now - since >= options.silenceBeforeRebind) return _transition(LinkState.lost);
    // Before the first reply the client is still connecting, not degraded.
    if (lastReplyAt == null && state == LinkState.connecting) return null;
    return _transition(LinkState.degraded);
  }

  /// The platform says the network changed. Ignored during the startup grace and before the first send, and
  /// when [networkId] names the network of the previous signal (the same network reported again). Returns
  /// whether it was taken into account.
  bool noteNetworkChanged(Duration now, {String? networkId}) {
    if (networkId != null) {
      // The identity is recorded even during the grace: the same network reported later is still a repeat.
      if (networkId == _lastNetworkId) return false;
      _lastNetworkId = networkId;
    }
    final first = _firstSendAt;
    if (first == null || now - first < options.startupGrace) return false;
    rebinds = 0;
    _nextRebindAt = null;
    _rebindRequested = true;
    return true;
  }

  /// Whether an offline warning may be emitted now (one per `offlineWarningInterval`).
  bool shouldWarn(Duration now) {
    final last = _lastWarningAt;
    if (last != null && now - last < options.offlineWarningInterval) return false;
    _lastWarningAt = now;
    return true;
  }

  LinkStatus status(Duration now) => LinkStatus(state,
      unansweredSends: unanswered, rebinds: rebinds, sinceLastReply: lastReplyAt == null ? null : now - lastReplyAt!);

  LinkState? _transition(LinkState next) {
    if (next == state) return null;
    state = next;
    return next;
  }
}
