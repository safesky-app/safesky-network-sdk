package app.safesky.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The unit conversions: the reference values every library checks, and the round trips. */
class UnitsTest {

    @Test
    fun referenceValues() {
        assertEquals(304.8, Units.feetToMetres(1000.0), 1e-9)
        assertEquals(1000.0, Units.metresToFeet(304.8), 1e-9)
        assertEquals(51.444444444, Units.knotsToMetresPerSecond(100.0), 1e-6)
        assertEquals(100.0, Units.metresPerSecondToKnots(51.444444444), 1e-6)
        assertEquals(2.54, Units.feetPerMinuteToMetresPerSecond(500.0), 1e-9)
        assertEquals(500.0, Units.metresPerSecondToFeetPerMinute(2.54), 1e-9)
        assertEquals(1.0, Units.kilometresToNauticalMiles(1.852), 1e-9)
        assertEquals(18.52, Units.nauticalMilesToKilometres(10.0), 1e-9)
    }

    @Test
    fun roundTripsZeroAndNegativeIncluded() {
        for (value in listOf(0.0, 1.0, 2500.0, -3.5)) {
            assertEquals(value, Units.metresToFeet(Units.feetToMetres(value)), 1e-9)
            assertEquals(value, Units.metresPerSecondToKnots(Units.knotsToMetresPerSecond(value)), 1e-9)
            assertEquals(value, Units.metresPerSecondToFeetPerMinute(Units.feetPerMinuteToMetresPerSecond(value)), 1e-9)
            assertEquals(value, Units.nauticalMilesToKilometres(Units.kilometresToNauticalMiles(value)), 1e-9)
        }
    }
}
