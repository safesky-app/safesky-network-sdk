"""The unit conversions: the reference values every library checks, and the round trips."""

import unittest

from safesky_network import units


class UnitsTest(unittest.TestCase):

    def test_reference_values(self):
        self.assertAlmostEqual(units.feet_to_metres(1000), 304.8, places=9)
        self.assertAlmostEqual(units.metres_to_feet(304.8), 1000, places=9)
        self.assertAlmostEqual(units.knots_to_metres_per_second(100), 51.444444444, places=6)
        self.assertAlmostEqual(units.metres_per_second_to_knots(51.444444444), 100, places=6)
        self.assertAlmostEqual(units.feet_per_minute_to_metres_per_second(500), 2.54, places=9)
        self.assertAlmostEqual(units.metres_per_second_to_feet_per_minute(2.54), 500, places=9)
        self.assertAlmostEqual(units.kilometres_to_nautical_miles(1.852), 1, places=9)
        self.assertAlmostEqual(units.nautical_miles_to_kilometres(10), 18.52, places=9)

    def test_round_trips_and_zero(self):
        for value in (0, 1, 2500, -3.5):
            self.assertAlmostEqual(units.metres_to_feet(units.feet_to_metres(value)), value, places=9)
            self.assertAlmostEqual(units.metres_per_second_to_knots(units.knots_to_metres_per_second(value)), value,
                                   places=9)
            self.assertAlmostEqual(units.metres_per_second_to_feet_per_minute(
                units.feet_per_minute_to_metres_per_second(value)), value, places=9)
            self.assertAlmostEqual(units.nautical_miles_to_kilometres(units.kilometres_to_nautical_miles(value)),
                                   value, places=9)


if __name__ == "__main__":
    unittest.main()
