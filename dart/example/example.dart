// Your first position: publishes one position of your aircraft to the SafeSky Network sandbox and
// prints the traffic around it.
//
//     SAFESKY_NETWORK_KEY=ssn_test_... dart run example/example.dart
//
// Create your app and your sandbox key in the SafeSky Network Developer Portal. For a complete
// flight, as an app on board flies it, run example/demo_circuit.dart.

import 'dart:io';

import 'package:safesky_network/safesky_network.dart';

Future<void> main() async {
  final key = Platform.environment['SAFESKY_NETWORK_KEY'];
  if (key == null || key.isEmpty) {
    stderr.writeln('Set SAFESKY_NETWORK_KEY to your sandbox key (ssn_test_...).');
    exitCode = 2;
    return;
  }
  final client = SafeSkyNetworkClient(key);
  try {
    final result = await client.sendPosition(const Position(
      id: 'my-aircraft-1', // your own identifier for this aircraft, never a name or an email
      latitude: 50.6943,
      longitude: 4.3907,
      altitude: 450, // metres AMSL (above mean sea level)
      groundSpeed: 42, // metres per second
      course: 270, // degrees, true
      aircraftType: 'MOTORPLANE',
    ));
    // Over UDP a lost reply is not an error: accepted is null and the next position follows.
    print('accepted: ${result.accepted}, ${result.traffic.length} aircraft around');
    for (final aircraft in result.traffic) {
      print('${aircraft.id} ${aircraft.aircraftType} ${aircraft.distance} m');
    }
  } finally {
    client.close();
  }
}
