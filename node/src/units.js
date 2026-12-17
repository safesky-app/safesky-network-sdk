// Unit conversions between the units of the Network API and the units pilots read.
//
// The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
// distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each function converts one way,
// exactly, with no rounding: round only when you display.
//
//   import { units } from '@safesky/network';
//   const position = { ..., altitude: units.feetToMetres(2500), groundSpeed: units.knotsToMetresPerSecond(90) };

const METRES_PER_FOOT = 0.3048;
const METRES_PER_SECOND_PER_KNOT = 1852 / 3600;
const METRES_PER_SECOND_PER_FOOT_PER_MINUTE = 0.3048 / 60;
const KILOMETRES_PER_NAUTICAL_MILE = 1.852;

export const units = Object.freeze({
  /** Feet to metres, for an altitude. */
  feetToMetres: (feet) => feet * METRES_PER_FOOT,
  /** Metres to feet, for an altitude. */
  metresToFeet: (metres) => metres / METRES_PER_FOOT,
  /** Knots to metres per second, for a ground speed. */
  knotsToMetresPerSecond: (knots) => knots * METRES_PER_SECOND_PER_KNOT,
  /** Metres per second to knots, for a ground speed. */
  metresPerSecondToKnots: (metresPerSecond) => metresPerSecond / METRES_PER_SECOND_PER_KNOT,
  /** Feet per minute to metres per second, for a vertical rate. */
  feetPerMinuteToMetresPerSecond: (feetPerMinute) => feetPerMinute * METRES_PER_SECOND_PER_FOOT_PER_MINUTE,
  /** Metres per second to feet per minute, for a vertical rate. */
  metresPerSecondToFeetPerMinute: (metresPerSecond) => metresPerSecond / METRES_PER_SECOND_PER_FOOT_PER_MINUTE,
  /** Kilometres to nautical miles, for a distance. */
  kilometresToNauticalMiles: (kilometres) => kilometres / KILOMETRES_PER_NAUTICAL_MILE,
  /** Nautical miles to kilometres, for a distance. */
  nauticalMilesToKilometres: (nauticalMiles) => nauticalMiles * KILOMETRES_PER_NAUTICAL_MILE,
});
