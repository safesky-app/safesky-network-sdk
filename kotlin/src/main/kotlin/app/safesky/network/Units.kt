package app.safesky.network

/**
 * Unit conversions between the units of the Network API and the units pilots read.
 *
 * The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
 * distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each function converts one way,
 * exactly, with no rounding: round only when you display.
 *
 * ```kotlin
 * Position(..., altitude = Units.feetToMetres(2500.0), groundSpeed = Units.knotsToMetresPerSecond(90.0))
 * ```
 */
object Units {
    private const val METRES_PER_FOOT = 0.3048
    private const val METRES_PER_SECOND_PER_KNOT = 1852.0 / 3600.0
    private const val METRES_PER_SECOND_PER_FOOT_PER_MINUTE = 0.3048 / 60.0
    private const val KILOMETRES_PER_NAUTICAL_MILE = 1.852

    /** Feet to metres, for an altitude. */
    @JvmStatic fun feetToMetres(feet: Double): Double = feet * METRES_PER_FOOT

    /** Metres to feet, for an altitude. */
    @JvmStatic fun metresToFeet(metres: Double): Double = metres / METRES_PER_FOOT

    /** Knots to metres per second, for a ground speed. */
    @JvmStatic fun knotsToMetresPerSecond(knots: Double): Double = knots * METRES_PER_SECOND_PER_KNOT

    /** Metres per second to knots, for a ground speed. */
    @JvmStatic fun metresPerSecondToKnots(metresPerSecond: Double): Double = metresPerSecond / METRES_PER_SECOND_PER_KNOT

    /** Feet per minute to metres per second, for a vertical rate. */
    @JvmStatic fun feetPerMinuteToMetresPerSecond(feetPerMinute: Double): Double =
        feetPerMinute * METRES_PER_SECOND_PER_FOOT_PER_MINUTE

    /** Metres per second to feet per minute, for a vertical rate. */
    @JvmStatic fun metresPerSecondToFeetPerMinute(metresPerSecond: Double): Double =
        metresPerSecond / METRES_PER_SECOND_PER_FOOT_PER_MINUTE

    /** Kilometres to nautical miles, for a distance. */
    @JvmStatic fun kilometresToNauticalMiles(kilometres: Double): Double = kilometres / KILOMETRES_PER_NAUTICAL_MILE

    /** Nautical miles to kilometres, for a distance. */
    @JvmStatic fun nauticalMilesToKilometres(nauticalMiles: Double): Double = nauticalMiles * KILOMETRES_PER_NAUTICAL_MILE
}
