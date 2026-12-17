namespace SafeSky.Network;

/// <summary>
/// Unit conversions between the units of the Network API and the units pilots read. The API speaks metres for
/// altitude, metres per second for ground speed and vertical rate, and metres for distance; a cockpit shows feet,
/// knots, feet per minute and nautical miles. Each method converts one way, exactly, with no rounding: round only
/// when you display.
/// </summary>
/// <example><code>
/// var altitude = Units.FeetToMetres(2500);
/// var groundSpeed = Units.KnotsToMetresPerSecond(90);
/// </code></example>
public static class Units
{
    private const double MetresPerFoot = 0.3048;
    private const double MetresPerSecondPerKnot = 1852.0 / 3600.0;
    private const double MetresPerSecondPerFootPerMinute = 0.3048 / 60.0;
    private const double KilometresPerNauticalMile = 1.852;

    /// <summary>Feet to metres, for an altitude.</summary>
    public static double FeetToMetres(double feet) => feet * MetresPerFoot;

    /// <summary>Metres to feet, for an altitude.</summary>
    public static double MetresToFeet(double metres) => metres / MetresPerFoot;

    /// <summary>Knots to metres per second, for a ground speed.</summary>
    public static double KnotsToMetresPerSecond(double knots) => knots * MetresPerSecondPerKnot;

    /// <summary>Metres per second to knots, for a ground speed.</summary>
    public static double MetresPerSecondToKnots(double metresPerSecond) => metresPerSecond / MetresPerSecondPerKnot;

    /// <summary>Feet per minute to metres per second, for a vertical rate.</summary>
    public static double FeetPerMinuteToMetresPerSecond(double feetPerMinute) =>
        feetPerMinute * MetresPerSecondPerFootPerMinute;

    /// <summary>Metres per second to feet per minute, for a vertical rate.</summary>
    public static double MetresPerSecondToFeetPerMinute(double metresPerSecond) =>
        metresPerSecond / MetresPerSecondPerFootPerMinute;

    /// <summary>Kilometres to nautical miles, for a distance.</summary>
    public static double KilometresToNauticalMiles(double kilometres) => kilometres / KilometresPerNauticalMile;

    /// <summary>Nautical miles to kilometres, for a distance.</summary>
    public static double NauticalMilesToKilometres(double nauticalMiles) => nauticalMiles * KilometresPerNauticalMile;
}
