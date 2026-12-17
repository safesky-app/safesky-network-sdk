package app.safesky.network;

/**
 * Unit conversions between the units of the Network API and the units pilots read.
 *
 * <p>The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
 * distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each method converts one way, exactly,
 * with no rounding: round only when you display.
 *
 * <pre>{@code
 * double altitude = Units.feetToMetres(2500);
 * double groundSpeed = Units.knotsToMetresPerSecond(90);
 * }</pre>
 */
public final class Units {

    private static final double METRES_PER_FOOT = 0.3048;
    private static final double METRES_PER_SECOND_PER_KNOT = 1852.0 / 3600.0;
    private static final double METRES_PER_SECOND_PER_FOOT_PER_MINUTE = 0.3048 / 60.0;
    private static final double KILOMETRES_PER_NAUTICAL_MILE = 1.852;

    private Units() {
    }

    /** Feet to metres, for an altitude. */
    public static double feetToMetres(double feet) {
        return feet * METRES_PER_FOOT;
    }

    /** Metres to feet, for an altitude. */
    public static double metresToFeet(double metres) {
        return metres / METRES_PER_FOOT;
    }

    /** Knots to metres per second, for a ground speed. */
    public static double knotsToMetresPerSecond(double knots) {
        return knots * METRES_PER_SECOND_PER_KNOT;
    }

    /** Metres per second to knots, for a ground speed. */
    public static double metresPerSecondToKnots(double metresPerSecond) {
        return metresPerSecond / METRES_PER_SECOND_PER_KNOT;
    }

    /** Feet per minute to metres per second, for a vertical rate. */
    public static double feetPerMinuteToMetresPerSecond(double feetPerMinute) {
        return feetPerMinute * METRES_PER_SECOND_PER_FOOT_PER_MINUTE;
    }

    /** Metres per second to feet per minute, for a vertical rate. */
    public static double metresPerSecondToFeetPerMinute(double metresPerSecond) {
        return metresPerSecond / METRES_PER_SECOND_PER_FOOT_PER_MINUTE;
    }

    /** Kilometres to nautical miles, for a distance. */
    public static double kilometresToNauticalMiles(double kilometres) {
        return kilometres / KILOMETRES_PER_NAUTICAL_MILE;
    }

    /** Nautical miles to kilometres, for a distance. */
    public static double nauticalMilesToKilometres(double nauticalMiles) {
        return nauticalMiles * KILOMETRES_PER_NAUTICAL_MILE;
    }
}
