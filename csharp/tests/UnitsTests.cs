namespace SafeSky.Network.Tests;

/// <summary>The unit conversions: the reference values every library checks, and the round trips.</summary>
public static class UnitsTests
{
    public static IEnumerable<(string, Func<Task>)> All() =>
    [
        ("units: reference values", Sync(ReferenceValues)),
        ("units: round trips, zero and negative included", Sync(RoundTrips)),
    ];

    private static Func<Task> Sync(Action test) => () =>
    {
        test();
        return Task.CompletedTask;
    };

    private static void Near(double expected, double actual, double tolerance, string what) =>
        Assert.True(Math.Abs(expected - actual) <= tolerance, $"{what}: {actual} is not {expected}");

    private static void ReferenceValues()
    {
        Near(304.8, Units.FeetToMetres(1000), 1e-9, "feet to metres");
        Near(1000, Units.MetresToFeet(304.8), 1e-9, "metres to feet");
        Near(51.444444444, Units.KnotsToMetresPerSecond(100), 1e-6, "knots to metres per second");
        Near(100, Units.MetresPerSecondToKnots(51.444444444), 1e-6, "metres per second to knots");
        Near(2.54, Units.FeetPerMinuteToMetresPerSecond(500), 1e-9, "feet per minute to metres per second");
        Near(500, Units.MetresPerSecondToFeetPerMinute(2.54), 1e-9, "metres per second to feet per minute");
        Near(1, Units.KilometresToNauticalMiles(1.852), 1e-9, "kilometres to nautical miles");
        Near(18.52, Units.NauticalMilesToKilometres(10), 1e-9, "nautical miles to kilometres");
    }

    private static void RoundTrips()
    {
        foreach (var value in new[] { 0, 1, 2500, -3.5 })
        {
            Near(value, Units.MetresToFeet(Units.FeetToMetres(value)), 1e-9, "feet");
            Near(value, Units.MetresPerSecondToKnots(Units.KnotsToMetresPerSecond(value)), 1e-9, "knots");
            Near(value, Units.MetresPerSecondToFeetPerMinute(Units.FeetPerMinuteToMetresPerSecond(value)), 1e-9,
                "feet per minute");
            Near(value, Units.NauticalMilesToKilometres(Units.KilometresToNauticalMiles(value)), 1e-9,
                "nautical miles");
        }
    }
}
