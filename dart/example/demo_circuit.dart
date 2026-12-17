// Flies a demo circuit against the SafeSky Network API sandbox.
//
// A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
// the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
// descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
// turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
// take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
//
//     export SAFESKY_NETWORK_KEY=ssn_test_...
//     dart run example/demo_circuit.dart
//     dart run example/demo_circuit.dart --fault knots            # see the check catch a wrong unit
//
// The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
// the check, and never lets them be used for a submission, which needs flights of your own integration (API
// specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
// a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
// aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.

import 'dart:io';
import 'dart:math';

import 'package:safesky_network/safesky_network.dart';

const double earthRadius = 6371000.0;
const int noticeSeconds = 10; // the landing notice: GROUNDED positions after the landing, then nothing
const double climbRate = 3; // metres per second, up and down
const List<String> faults = ['knots', 'feet', 'fpm', 'ellipsoid', 'jump', 'new-id'];
const String callSign = 'DEMO'; // marks a demo flight for the technical check: scored, never used for a submission

// The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
// whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
// everywhere or nowhere.
const List<(double, double)> route = [
  (0, 0),
  (2000, 0),
  (5500, -2500),
  (8000, 2500),
  (4500, 6000),
  (1500, 1500),
  (-1500, 1500),
  (-1500, 0),
  (0, 0),
];
const double turnRate = 3 * pi / 180; // a rate one turn, radians per second

/// The point [distance] metres away from ([lat], [lng]) on [bearing] degrees.
(double, double) destination(double lat, double lng, double bearing, double distance) {
  final d = distance / earthRadius, b = bearing * pi / 180, p1 = lat * pi / 180, l1 = lng * pi / 180;
  final p2 = asin(sin(p1) * cos(d) + cos(p1) * sin(d) * cos(b));
  final l2 = l1 + atan2(sin(b) * sin(d) * cos(p1), cos(d) - sin(p1) * sin(p2));
  return (p2 * 180 / pi, (l2 * 180 / pi + 540) % 360 - 180);
}

/// Initial bearing from the first point to the second, degrees clockwise from true north.
double bearing(double lat1, double lng1, double lat2, double lng2) {
  final p1 = lat1 * pi / 180, p2 = lat2 * pi / 180, dl = (lng2 - lng1) * pi / 180;
  final y = sin(dl) * cos(p2), x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl);
  return (atan2(y, x) * 180 / pi + 360) % 360;
}

/// The options, with their default and help, in the order of `--help`.
final Map<String, (String?, String)> options = {
  'key': (Platform.environment['SAFESKY_NETWORK_KEY'], 'a sandbox key, ssn_test_...'),
  'lat': ('50.56814', 'airfield latitude, degrees'),
  'lng': ('4.435219', 'airfield longitude, degrees'),
  'elevation': ('160', 'airfield elevation, metres AMSL (above mean sea level)'),
  'heading': ('250', 'take off and landing heading, degrees true'),
  'height': ('400', 'height of the tour above the airfield, metres'),
  'speed': ('30', 'ground speed in the air, metres per second'),
  'minutes': ('16', 'time in the air, the route scaled to it'),
  'interval': ('1', 'seconds between two positions, 1 at least'),
  'id': ('demo-circuit-1', 'your identifier for the aircraft'),
  'type': ('MOTORPLANE', 'aircraft type, for example GLIDER or PARA_GLIDER'),
  'fault': ('', 'reproduce one classic mistake: ${faults.join(', ')}'),
  'transport': ('udp', 'udp, as an app on board sends; https for a desk test'),
  'layout': ('binary', 'UDP layout, binary or text'),
};

const usage = 'usage: dart run example/demo_circuit.dart [--help] [--key KEY] [--lat LAT] [--lng LNG] '
    '[--elevation ELEVATION] [--heading HEADING] [--height HEIGHT] [--speed SPEED] [--minutes MINUTES] '
    '[--interval INTERVAL] [--id ID] [--type TYPE] [--fault FAULT] [--transport {udp,https}] '
    '[--layout {binary,text}]';

void help() {
  print(usage);
  print('\nFly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,\n'
      'a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.\n'
      '\noptions:');
  print('  --help'.padRight(24) + 'show this help message and exit');
  options.forEach((name, o) {
    final shown = name == 'key' || name == 'fault'
        ? ''
        : name == 'lat'
            ? ' (default: ${o.$1}, Baisy-Thy EBBY)'
            : ' (default: ${o.$1})';
    print('  --$name ${name.toUpperCase()}'.padRight(24) + o.$2 + shown);
  });
}

Never fail(String message) {
  stderr.writeln(usage);
  stderr.writeln('demo_circuit: error: $message');
  exit(2);
}

/// `--name value` and `--name=value`, as argparse reads them.
Map<String, String?> parse(List<String> args) {
  final values = {for (final e in options.entries) e.key: e.value.$1};
  for (var i = 0; i < args.length; i++) {
    final arg = args[i];
    if (arg == '--help' || arg == '-h') {
      help();
      exit(0);
    }
    if (!arg.startsWith('--')) fail('unrecognised argument: $arg');
    final eq = arg.indexOf('=');
    final name = eq < 0 ? arg.substring(2) : arg.substring(2, eq);
    if (!options.containsKey(name)) fail('unrecognised argument: $arg');
    if (eq >= 0) {
      values[name] = arg.substring(eq + 1);
    } else {
      if (i + 1 >= args.length) fail('argument --$name: expected one argument');
      values[name] = args[++i];
    }
  }
  return values;
}

double number(Map<String, String?> values, String name) =>
    double.tryParse(values[name] ?? '') ?? fail("argument --$name: invalid float value: '${values[name]}'");

String two(int v) => v.toString().padLeft(2, '0');

/// What the aircraft reports at one instant, before any fault.
class Sample {
  Sample({
    required this.latitude,
    required this.longitude,
    required this.altitude,
    required this.groundSpeed,
    required this.course,
    required this.verticalRate,
    required this.status,
    required this.airborneSeconds,
  });

  double latitude;
  double longitude;
  double altitude;
  double groundSpeed;
  double course;
  double verticalRate;
  final String status;

  /// Seconds since take off, null on the ground.
  final double? airborneSeconds;
}

/// A straight segment of the route from [from] along the unit vector [u], or, when [centre] is set, an arc of the
/// turn radius around it from the angle [start], turning left when [sign] is 1 and right when it is -1.
class Segment {
  Segment.line(this.length, (double, double) this.from, (double, double) this.u)
      : centre = null,
        start = 0,
        sign = 0;
  Segment.arc(this.length, (double, double) this.centre, this.start, this.sign)
      : from = null,
        u = null;

  final double length;
  final (double, double)? from, u, centre;
  final double start, sign;
}

/// The route flown at [speed] for about [airborneSeconds]: its length and the point (f, l) at a distance along it.
class Route {
  Route(double airborneSeconds, double speed) {
    final legs = <({double len, (double, double) u})>[];
    for (var i = 1; i < route.length; i++) {
      final df = route[i].$1 - route[i - 1].$1, dl = route[i].$2 - route[i - 1].$2, len = hypot(df, dl);
      legs.add((len: len, u: (df / len, dl / len)));
    }
    // The signed turn at each inner point, left positive.
    final turns = <double>[];
    for (var i = 1; i < legs.length; i++) {
      final a = legs[i - 1].u, b = legs[i].u;
      turns.add(atan2(a.$1 * b.$2 - a.$2 * b.$1, a.$1 * b.$1 + a.$2 * b.$2));
    }
    double half(int i) => i >= 0 && i < turns.length ? tan(turns[i].abs() / 2) : 0;
    final p = legs.fold(0.0, (sum, g) => sum + g.len);
    final g = turns.fold(0.0, (sum, d) => sum + 2 * tan(d.abs() / 2) - d.abs());
    final f = [for (var i = 0; i < legs.length; i++) legs[i].len / (half(i - 1) + half(i))].reduce(min);
    // Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
    // otherwise the largest radius they hold.
    final want = airborneSeconds * speed, r0 = speed / turnRate;
    var k = (want + r0 * g) / p, r = r0;
    if (r0 > k * f) {
      k = want / (p - f * g);
      r = k * f;
    }
    radius = r;
    var cursor = (0.0, 0.0);
    for (var i = 0; i < legs.length; i++) {
      final v = (route[i + 1].$1 * k, route[i + 1].$2 * k), a = legs[i].u, t = r * half(i);
      final t1 = (v.$1 - a.$1 * t, v.$2 - a.$2 * t);
      segments.add(Segment.line(hypot(t1.$1 - cursor.$1, t1.$2 - cursor.$2), cursor, a));
      if (i == turns.length) break;
      final d = turns[i], sign = d.sign, b = legs[i + 1].u;
      final c = (t1.$1 - sign * a.$2 * r, t1.$2 + sign * a.$1 * r);
      segments.add(Segment.arc(r * d.abs(), c, atan2(t1.$2 - c.$2, t1.$1 - c.$1), sign));
      cursor = (v.$1 + b.$1 * t, v.$2 + b.$2 * t);
    }
    length = segments.fold(0.0, (sum, g) => sum + g.length);
  }

  final List<Segment> segments = [];
  late final double radius, length;

  /// The point [distance] metres along the route.
  (double, double) at(double distance) {
    var s = distance;
    for (var n = 0; n < segments.length; n++) {
      final g = segments[n];
      if (s <= g.length || n == segments.length - 1) {
        final from = g.from, u = g.u, c = g.centre;
        if (from != null && u != null) return (from.$1 + u.$1 * s, from.$2 + u.$2 * s);
        final th = g.start + g.sign * s / radius;
        return (c!.$1 + radius * cos(th), c.$2 + radius * sin(th));
      }
      s -= g.length;
    }
    return (0, 0);
  }
}

double hypot(double x, double y) => sqrt(x * x + y * y);

/// The flight as a function of the time since the first position, in seconds: what the aircraft reports before any
/// fault. It takes off from the airfield, flies the route and lands where it took off.
class Circuit {
  Circuit({
    required this.lat,
    required this.lng,
    required this.elevation,
    required this.heading,
    required this.height,
    required this.speed,
    required double minutes,
  }) : path = Route(minutes * 60, speed) {
    airborneTime = path.length / speed;
    climb = height / climbRate;
    // Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
    total = airborneTime + noticeSeconds;
  }

  final double lat, lng, elevation, heading, height, speed;
  final Route path;
  late final double airborneTime, climb, total;

  /// The point on the route [tau] seconds after take off.
  (double, double) at(double tau) {
    final (f, l) = path.at(min(path.length, speed * tau));
    return destination(lat, lng, heading - atan2(l, f) * 180 / pi, hypot(f, l));
  }

  Sample sample(double t) {
    if (t > airborneTime) {
      return Sample(
          latitude: lat,
          longitude: lng,
          altitude: elevation,
          groundSpeed: 0,
          course: 0,
          verticalRate: 0,
          status: grounded,
          airborneSeconds: null);
    }
    final tau = t;
    final (pLat, pLng) = at(tau);
    // The course looks one second ahead, or one second back at the end of the route.
    final ((fromLat, fromLng), (toLat, toLng)) =
        tau + 1 <= airborneTime ? ((pLat, pLng), at(tau + 1)) : (at(tau - 1), (pLat, pLng));
    final altitude = tau < climb
        ? elevation + climbRate * tau
        : tau > airborneTime - climb
            ? elevation + climbRate * (airborneTime - tau)
            : elevation + height;
    final verticalRate = tau < climb ? climbRate : (tau > airborneTime - climb ? -climbRate : 0.0);
    return Sample(
        latitude: pLat,
        longitude: pLng,
        altitude: altitude,
        groundSpeed: speed,
        course: bearing(fromLat, fromLng, toLat, toLng),
        verticalRate: verticalRate,
        status: airborne,
        airborneSeconds: tau);
  }
}

/// One classic mistake, applied to what the aircraft reports (API specification 4.7). Returns the id to send.
String applyFault(String fault, Sample p, String id, double t, Circuit circuit) {
  if (fault == 'knots') p.groundSpeed *= 1.944;
  if (fault == 'feet') p.altitude *= 3.281;
  if (fault == 'ellipsoid') p.altitude += 45;
  if (fault == 'fpm') p.verticalRate *= 196.85;
  final tau = p.airborneSeconds;
  if (fault == 'jump' && tau != null && tau > 0 && tau.round() % 120 == 0) {
    final (jLat, jLng) = destination(p.latitude, p.longitude, 90, 2000);
    p.latitude = jLat;
    p.longitude = jLng;
  }
  // A device that regenerates its id halfway keeps the new one until it is switched off.
  if (fault == 'new-id' && t > circuit.airborneTime / 2) return '$id-2';
  return id;
}

double tenth(double v) => (v * 10).round() / 10;

Future<void> main(List<String> args) async {
  final values = parse(args);
  final lat = number(values, 'lat'), lng = number(values, 'lng'), elevation = number(values, 'elevation');
  final heading = number(values, 'heading'), height = number(values, 'height');
  final speed = number(values, 'speed'), minutes = number(values, 'minutes'), interval = number(values, 'interval');
  final id = values['id']!, type = values['type']!, fault = values['fault'] ?? '';
  final transport = values['transport'];
  final layout = values['layout'];
  if (transport == 'auto') {
    fail(
        '--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.');
  }
  if (transport != 'udp' && transport != 'https') {
    fail("argument --transport: invalid choice: '$transport' (choose from 'udp', 'https')");
  }
  if (layout != 'binary' && layout != 'text') {
    fail("argument --layout: invalid choice: '$layout' (choose from 'binary', 'text')");
  }
  if (fault.isNotEmpty && !faults.contains(fault)) {
    fail("argument --fault: invalid choice: '$fault' (choose from ${faults.map((f) => "'$f'").join(', ')})");
  }
  final key = values['key'];
  if (key == null || !key.startsWith('ssn_test_')) {
    stderr.writeln('Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.');
    exit(2);
  }
  if (speed <= 0 || minutes <= 0) {
    stderr.writeln('--speed and --minutes: above 0.');
    exit(2);
  }
  if (interval < 1) {
    stderr.writeln('--interval: 1 second at least, the cadence the API accepts per aircraft.');
    exit(2);
  }

  final circuit = Circuit(
      lat: lat, lng: lng, elevation: elevation, heading: heading, height: height, speed: speed, minutes: minutes);
  final chosen = transport == 'https' ? Transport.https : Transport.udp;
  final client =
      SafeSkyNetworkClient(key, transport: chosen, udpLayout: layout == 'text' ? UdpLayout.text : UdpLayout.binary);
  final startedAt = DateTime.now();
  var sent = 0;
  try {
    print('Flying ${(circuit.airborneTime / 60).round()} minutes from $lat, $lng (${elevation.round()} m) as $id over '
        '${transport!.toUpperCase()}'
        '${transport != 'https' ? ' ($layout)' : ''}'
        '${fault.isNotEmpty ? ', with the fault "$fault"' : ''}.');
    for (var step = 0;; step++) {
      final t = step * interval;
      if (t > circuit.total) break;
      final p = circuit.sample(t);
      final sentId = applyFault(fault, p, id, t, circuit);
      final now = DateTime.now();
      final position = Position(
        id: sentId,
        latitude: p.latitude,
        longitude: p.longitude,
        altitude: p.altitude.roundToDouble(),
        groundSpeed: tenth(p.groundSpeed),
        course: tenth(p.course),
        aircraftType: type,
        status: p.status,
        verticalRate: tenth(p.verticalRate),
        callSign: callSign,
        lastUpdate: now.millisecondsSinceEpoch ~/ 1000,
      );
      final SendResult result;
      try {
        result = await client.sendPosition(position, transport: chosen);
      } on RefusedException catch (e) {
        stderr.writeln('Refused: ${e.reason} (${e.field}): ${e.message}');
        exitCode = 1;
        return;
      }
      sent++;
      TrafficItem? nearest;
      for (final a in result.traffic) {
        if (a.distance != null && (nearest == null || a.distance! < nearest.distance!)) nearest = a;
      }
      var state = result.accepted == null
          ? 'no answer (link ${result.link?.state.name ?? "unknown"})'
          : '${result.traffic.length} aircraft around';
      if (nearest != null) {
        state += ', nearest ${nearest.callSign ?? nearest.id} at ${(nearest.distance! / 1000).toStringAsFixed(1)} km';
      }
      final clock = DateTime.now();
      print('${two(clock.hour)}:${two(clock.minute)}:${two(clock.second)} ${position.status.toLowerCase().padRight(8)} '
          '${position.latitude.toStringAsFixed(5)} ${position.longitude.toStringAsFixed(5)} '
          '${position.altitude.round()} m $state');
      // Stay on the planned clock, whatever a request took.
      final wait =
          startedAt.add(Duration(milliseconds: ((step + 1) * interval * 1000).round())).difference(DateTime.now());
      if (wait > Duration.zero) await Future<void>.delayed(wait);
    }
  } finally {
    client.close();
  }
  print(
      'Landed after $sent positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.');
}
