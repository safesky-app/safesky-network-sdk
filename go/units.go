package safeskynetwork

// Unit conversions between the units of the Network API and the units pilots read.
//
// The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
// distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each function converts one way,
// exactly, with no rounding: round only when you display.
//
//	altitude := safeskynetwork.FeetToMetres(2500)
//	groundSpeed := safeskynetwork.KnotsToMetresPerSecond(90)

const (
	metresPerFoot                   = 0.3048
	metresPerSecondPerKnot          = 1852.0 / 3600.0
	metresPerSecondPerFootPerMinute = 0.3048 / 60.0
	kilometresPerNauticalMile       = 1.852
)

// FeetToMetres converts feet to metres, for an altitude.
func FeetToMetres(feet float64) float64 { return feet * metresPerFoot }

// MetresToFeet converts metres to feet, for an altitude.
func MetresToFeet(metres float64) float64 { return metres / metresPerFoot }

// KnotsToMetresPerSecond converts knots to metres per second, for a ground speed.
func KnotsToMetresPerSecond(knots float64) float64 { return knots * metresPerSecondPerKnot }

// MetresPerSecondToKnots converts metres per second to knots, for a ground speed.
func MetresPerSecondToKnots(metresPerSecond float64) float64 {
	return metresPerSecond / metresPerSecondPerKnot
}

// FeetPerMinuteToMetresPerSecond converts feet per minute to metres per second, for a vertical rate.
func FeetPerMinuteToMetresPerSecond(feetPerMinute float64) float64 {
	return feetPerMinute * metresPerSecondPerFootPerMinute
}

// MetresPerSecondToFeetPerMinute converts metres per second to feet per minute, for a vertical rate.
func MetresPerSecondToFeetPerMinute(metresPerSecond float64) float64 {
	return metresPerSecond / metresPerSecondPerFootPerMinute
}

// KilometresToNauticalMiles converts kilometres to nautical miles, for a distance.
func KilometresToNauticalMiles(kilometres float64) float64 {
	return kilometres / kilometresPerNauticalMile
}

// NauticalMilesToKilometres converts nautical miles to kilometres, for a distance.
func NauticalMilesToKilometres(nauticalMiles float64) float64 {
	return nauticalMiles * kilometresPerNauticalMile
}
