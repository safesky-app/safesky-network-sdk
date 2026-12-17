package safeskynetwork

// The unit conversions: the reference values every library checks, and the round trips.

import (
	"math"
	"testing"
)

func near(t *testing.T, what string, expected, actual, tolerance float64) {
	t.Helper()
	if math.Abs(expected-actual) > tolerance {
		t.Errorf("%s: %v is not %v", what, actual, expected)
	}
}

func TestUnitsReferenceValues(t *testing.T) {
	near(t, "feet to metres", 304.8, FeetToMetres(1000), 1e-9)
	near(t, "metres to feet", 1000, MetresToFeet(304.8), 1e-9)
	near(t, "knots to metres per second", 51.444444444, KnotsToMetresPerSecond(100), 1e-6)
	near(t, "metres per second to knots", 100, MetresPerSecondToKnots(51.444444444), 1e-6)
	near(t, "feet per minute to metres per second", 2.54, FeetPerMinuteToMetresPerSecond(500), 1e-9)
	near(t, "metres per second to feet per minute", 500, MetresPerSecondToFeetPerMinute(2.54), 1e-9)
	near(t, "kilometres to nautical miles", 1, KilometresToNauticalMiles(1.852), 1e-9)
	near(t, "nautical miles to kilometres", 18.52, NauticalMilesToKilometres(10), 1e-9)
}

func TestUnitsRoundTrips(t *testing.T) {
	for _, value := range []float64{0, 1, 2500, -3.5} {
		near(t, "feet", value, MetresToFeet(FeetToMetres(value)), 1e-9)
		near(t, "knots", value, MetresPerSecondToKnots(KnotsToMetresPerSecond(value)), 1e-9)
		near(t, "feet per minute", value, MetresPerSecondToFeetPerMinute(FeetPerMinuteToMetresPerSecond(value)), 1e-9)
		near(t, "nautical miles", value, NauticalMilesToKilometres(KilometresToNauticalMiles(value)), 1e-9)
	}
}
