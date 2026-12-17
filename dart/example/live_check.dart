// Checks the library against the SafeSky Network API sandbox, one line per step.
//
//     dart run example/live_check.dart ssn_test_...
//     SAFESKY_NETWORK_KEY=ssn_test_... dart run example/live_check.dart
//
// Exits with 1 on anything unexpected, 2 without a sandbox key.

import 'dart:io';

import 'package:safesky_network/safesky_network.dart';

const lang = 'dart';
var failures = 0;

Position pos(String ident, {double latitude = 50.8798, double altitude = 450}) => Position(
      id: ident,
      latitude: latitude,
      longitude: 4.7005,
      altitude: altitude,
      groundSpeed: 42,
      course: 90,
      aircraftType: 'MOTORPLANE',
      callSign: 'SDKTEST',
    );

void line(String step, bool ok, String detail) {
  if (!ok) failures++;
  print('${ok ? 'ok  ' : 'FAIL'} $step: $detail');
}

/// Runs one step; an exception is a failure of that step, and the next steps still run.
Future<void> step(String name, Future<void> Function() body) async {
  try {
    await body();
  } catch (e) {
    line(name, false, '$e');
  }
}

/// A position that the API must refuse with the reason `units`.
Future<void> refused(String name, Future<Object?> Function() send) async {
  try {
    await send();
    line(name, false, 'no refusal');
  } on RefusedException catch (e) {
    line(name, e.reason == 'units', '${e.status} ${e.reason} ${e.field}');
  } catch (e) {
    line(name, false, '$e');
  }
}

Future<void> main(List<String> args) async {
  final key = args.isNotEmpty ? args.first : Platform.environment['SAFESKY_NETWORK_KEY'];
  if (key == null || !key.startsWith('ssn_test_')) {
    stderr.writeln('Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.');
    exit(2);
  }
  final client = SafeSkyNetworkClient(key);
  final text = SafeSkyNetworkClient(key, udpLayout: UdpLayout.text);
  try {
    await step('health', () async {
      final h = await client.health();
      line('health', h['ok'] == true, '$h');
    });
    await step('udp binary', () async {
      final r = await client.sendPosition(pos('$lang-udp-bin'));
      line('udp binary', r.accepted == true, 'accepted ${r.accepted}, ${r.traffic.length} aircraft');
    });
    await step('udp text', () async {
      final r = await text.sendPosition(pos('$lang-udp-txt', latitude: 50.8801));
      line('udp text', r.accepted == true, 'accepted ${r.accepted}, ${r.traffic.length} aircraft');
    });
    await step('https', () async {
      final r =
          await client.sendPosition(pos('$lang-https', latitude: 50.8805), transport: Transport.https, radius: 5000);
      final signs = r.traffic.map((t) => t.callSign).take(5).toList();
      line('https', r.accepted == true, 'accepted ${r.accepted}, ${r.traffic.length} aircraft; $signs');
    });
    await step('batch', () async {
      final b =
          await client.sendPositions([for (var i = 0; i < 3; i++) pos('$lang-fleet-$i', latitude: 50.880 + i / 1000)]);
      line('batch', b.acceptedCount == 3 && b.refused.isEmpty,
          '${b.acceptedCount} accepted, ${b.refused.length} refused ${b.refused}');
    });
    await Future<void>.delayed(const Duration(seconds: 3));
    await step('traffic around', () async {
      final t = await client.getTraffic(50.8798, 4.7005, radius: 3000);
      final ours = t.traffic.where((x) => x.callSign == 'SDKTEST').length;
      line('traffic around', true, '${t.traffic.length} aircraft, SDKTEST: $ours, limits: ${t.limits}');
    });
    await step('box', () async {
      final b = await client.getTrafficInBox(50.5, 4.0, 51.0, 4.9);
      line('box', true, '${b.traffic.length} aircraft, limits: ${b.limits}');
    });
    await refused('refusal over https',
        () => client.sendPosition(pos('$lang-refused-https', altitude: 99999), transport: Transport.https));
    await refused('refusal over udp', () => client.sendPosition(pos('$lang-refused-udp', altitude: 20000)));
  } finally {
    client.close();
    text.close();
  }
  print(failures == 0 ? 'All checks passed.' : '$failures check(s) failed.');
  exit(failures == 0 ? 0 : 1);
}
