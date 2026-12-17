/// Unit conversions between the units of the Network API and the units pilots read.
///
/// The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
/// distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each function converts one way,
/// exactly, with no rounding: round only when you display.
///
/// ```dart
/// final position = Position(..., altitude: Units.feetToMetres(2500), groundSpeed: Units.knotsToMetresPerSecond(90));
/// ```
class Units {
  Units._();

  static const double _metresPerFoot = 0.3048;
  static const double _metresPerSecondPerKnot = 1852 / 3600;
  static const double _metresPerSecondPerFootPerMinute = 0.3048 / 60;
  static const double _kilometresPerNauticalMile = 1.852;

  /// Feet to metres, for an altitude.
  static double feetToMetres(num feet) => feet * _metresPerFoot;

  /// Metres to feet, for an altitude.
  static double metresToFeet(num metres) => metres / _metresPerFoot;

  /// Knots to metres per second, for a ground speed.
  static double knotsToMetresPerSecond(num knots) => knots * _metresPerSecondPerKnot;

  /// Metres per second to knots, for a ground speed.
  static double metresPerSecondToKnots(num metresPerSecond) => metresPerSecond / _metresPerSecondPerKnot;

  /// Feet per minute to metres per second, for a vertical rate.
  static double feetPerMinuteToMetresPerSecond(num feetPerMinute) => feetPerMinute * _metresPerSecondPerFootPerMinute;

  /// Metres per second to feet per minute, for a vertical rate.
  static double metresPerSecondToFeetPerMinute(num metresPerSecond) =>
      metresPerSecond / _metresPerSecondPerFootPerMinute;

  /// Kilometres to nautical miles, for a distance.
  static double kilometresToNauticalMiles(num kilometres) => kilometres / _kilometresPerNauticalMile;

  /// Nautical miles to kilometres, for a distance.
  static double nauticalMilesToKilometres(num nauticalMiles) => nauticalMiles * _kilometresPerNauticalMile;
}
