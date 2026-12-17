"""Unit conversions between the units of the Network API and the units pilots read.

The API speaks metres for altitude, metres per second for ground speed and vertical rate, and metres for
distance; a cockpit shows feet, knots, feet per minute and nautical miles. Each function converts one way, exactly,
with no rounding: round only when you display.

    from safesky_network import units

    position = Position(..., altitude=units.feet_to_metres(2500), ground_speed=units.knots_to_metres_per_second(90))
"""

METRES_PER_FOOT = 0.3048
METRES_PER_SECOND_PER_KNOT = 1852 / 3600
METRES_PER_SECOND_PER_FOOT_PER_MINUTE = 0.3048 / 60
KILOMETRES_PER_NAUTICAL_MILE = 1.852


def feet_to_metres(feet: float) -> float:
    """Feet to metres, for an altitude."""
    return feet * METRES_PER_FOOT


def metres_to_feet(metres: float) -> float:
    """Metres to feet, for an altitude."""
    return metres / METRES_PER_FOOT


def knots_to_metres_per_second(knots: float) -> float:
    """Knots to metres per second, for a ground speed."""
    return knots * METRES_PER_SECOND_PER_KNOT


def metres_per_second_to_knots(metres_per_second: float) -> float:
    """Metres per second to knots, for a ground speed."""
    return metres_per_second / METRES_PER_SECOND_PER_KNOT


def feet_per_minute_to_metres_per_second(feet_per_minute: float) -> float:
    """Feet per minute to metres per second, for a vertical rate."""
    return feet_per_minute * METRES_PER_SECOND_PER_FOOT_PER_MINUTE


def metres_per_second_to_feet_per_minute(metres_per_second: float) -> float:
    """Metres per second to feet per minute, for a vertical rate."""
    return metres_per_second / METRES_PER_SECOND_PER_FOOT_PER_MINUTE


def kilometres_to_nautical_miles(kilometres: float) -> float:
    """Kilometres to nautical miles, for a distance."""
    return kilometres / KILOMETRES_PER_NAUTICAL_MILE


def nautical_miles_to_kilometres(nautical_miles: float) -> float:
    """Nautical miles to kilometres, for a distance."""
    return nautical_miles * KILOMETRES_PER_NAUTICAL_MILE
