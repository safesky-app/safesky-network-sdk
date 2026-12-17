// The unit conversions: the reference values every library checks, and the round trips.

import assert from 'node:assert/strict';
import { describe, it } from 'node:test';

import { units } from '../src/index.js';

const near = (actual, expected, tolerance = 1e-9) =>
  assert.ok(Math.abs(actual - expected) <= tolerance, `${actual} is not ${expected}`);

describe('units', () => {
  it('gives the reference values', () => {
    near(units.feetToMetres(1000), 304.8);
    near(units.metresToFeet(304.8), 1000);
    near(units.knotsToMetresPerSecond(100), 51.444444444, 1e-6);
    near(units.metresPerSecondToKnots(51.444444444), 100, 1e-6);
    near(units.feetPerMinuteToMetresPerSecond(500), 2.54);
    near(units.metresPerSecondToFeetPerMinute(2.54), 500);
    near(units.kilometresToNauticalMiles(1.852), 1);
    near(units.nauticalMilesToKilometres(10), 18.52);
  });

  it('comes back to the same value, zero and negative included', () => {
    for (const value of [0, 1, 2500, -3.5]) {
      near(units.metresToFeet(units.feetToMetres(value)), value);
      near(units.metresPerSecondToKnots(units.knotsToMetresPerSecond(value)), value);
      near(units.metresPerSecondToFeetPerMinute(units.feetPerMinuteToMetresPerSecond(value)), value);
      near(units.nauticalMilesToKilometres(units.kilometresToNauticalMiles(value)), value);
    }
  });
});
