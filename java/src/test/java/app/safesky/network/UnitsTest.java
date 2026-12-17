package app.safesky.network;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The unit conversions: the reference values every library checks, and the round trips. */
class UnitsTest {

    @Test
    void referenceValues() {
        assertEquals(304.8, Units.feetToMetres(1000), 1e-9);
        assertEquals(1000, Units.metresToFeet(304.8), 1e-9);
        assertEquals(51.444444444, Units.knotsToMetresPerSecond(100), 1e-6);
        assertEquals(100, Units.metresPerSecondToKnots(51.444444444), 1e-6);
        assertEquals(2.54, Units.feetPerMinuteToMetresPerSecond(500), 1e-9);
        assertEquals(500, Units.metresPerSecondToFeetPerMinute(2.54), 1e-9);
        assertEquals(1, Units.kilometresToNauticalMiles(1.852), 1e-9);
        assertEquals(18.52, Units.nauticalMilesToKilometres(10), 1e-9);
    }

    @Test
    void roundTripsZeroAndNegativeIncluded() {
        for (double value : new double[] {0, 1, 2500, -3.5}) {
            assertEquals(value, Units.metresToFeet(Units.feetToMetres(value)), 1e-9);
            assertEquals(value, Units.metresPerSecondToKnots(Units.knotsToMetresPerSecond(value)), 1e-9);
            assertEquals(value, Units.metresPerSecondToFeetPerMinute(Units.feetPerMinuteToMetresPerSecond(value)), 1e-9);
            assertEquals(value, Units.nauticalMilesToKilometres(Units.kilometresToNauticalMiles(value)), 1e-9);
        }
    }
}
