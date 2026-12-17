// The unit conversions: the reference values every library checks, and the round trips.

import 'package:safesky_network/safesky_network.dart';
import 'package:test/test.dart';

void main() {
  test('reference values', () {
    expect(Units.feetToMetres(1000), closeTo(304.8, 1e-9));
    expect(Units.metresToFeet(304.8), closeTo(1000, 1e-9));
    expect(Units.knotsToMetresPerSecond(100), closeTo(51.444444444, 1e-6));
    expect(Units.metresPerSecondToKnots(51.444444444), closeTo(100, 1e-6));
    expect(Units.feetPerMinuteToMetresPerSecond(500), closeTo(2.54, 1e-9));
    expect(Units.metresPerSecondToFeetPerMinute(2.54), closeTo(500, 1e-9));
    expect(Units.kilometresToNauticalMiles(1.852), closeTo(1, 1e-9));
    expect(Units.nauticalMilesToKilometres(10), closeTo(18.52, 1e-9));
  });

  test('round trips, zero and negative included', () {
    for (final value in [0, 1, 2500, -3.5]) {
      expect(Units.metresToFeet(Units.feetToMetres(value)), closeTo(value, 1e-9));
      expect(Units.metresPerSecondToKnots(Units.knotsToMetresPerSecond(value)), closeTo(value, 1e-9));
      expect(Units.metresPerSecondToFeetPerMinute(Units.feetPerMinuteToMetresPerSecond(value)), closeTo(value, 1e-9));
      expect(Units.nauticalMilesToKilometres(Units.kilometresToNauticalMiles(value)), closeTo(value, 1e-9));
    }
  });
}
