"""Flies a demo circuit against the SafeSky Network API sandbox.

A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.

    export SAFESKY_NETWORK_KEY=ssn_test_...
    python examples/demo_circuit.py
    python examples/demo_circuit.py --fault knots            # see the check catch a wrong unit

The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
the check, and never lets them be used for a submission, which needs flights of your own integration (API
specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.
"""

from __future__ import annotations

import argparse
import math
import os
import sys
import time
from dataclasses import dataclass, replace

from safesky_network import AIRBORNE, GROUNDED, Client, Position, RefusedError

EARTH_RADIUS = 6371000.0
NOTICE_SECONDS = 10  # the landing notice: GROUNDED positions after the landing, then nothing
CLIMB_RATE = 3.0  # metres per second, up and down
FAULTS = ("knots", "feet", "fpm", "ellipsoid", "jump", "new-id")
CALL_SIGN = "DEMO"  # marks a demo flight for the technical check: scored, never used for a submission

# The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
# whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
# everywhere or nowhere.
ROUTE = ((0, 0), (2000, 0), (5500, -2500), (8000, 2500), (4500, 6000), (1500, 1500), (-1500, 1500), (-1500, 0), (0, 0))
TURN_RATE = math.radians(3)  # a rate one turn, radians per second


def destination(lat: float, lng: float, bearing_deg: float, distance: float):
    """The point ``distance`` metres away from (lat, lng) on ``bearing_deg`` degrees."""
    d, b = distance / EARTH_RADIUS, math.radians(bearing_deg)
    p1, l1 = math.radians(lat), math.radians(lng)
    p2 = math.asin(math.sin(p1) * math.cos(d) + math.cos(p1) * math.sin(d) * math.cos(b))
    l2 = l1 + math.atan2(math.sin(b) * math.sin(d) * math.cos(p1), math.cos(d) - math.sin(p1) * math.sin(p2))
    return math.degrees(p2), (math.degrees(l2) + 540) % 360 - 180


def bearing(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    """Initial bearing from the first point to the second, degrees clockwise from true north."""
    p1, p2, dl = math.radians(lat1), math.radians(lat2), math.radians(lng2 - lng1)
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360) % 360


@dataclass
class Sample:
    """What the aircraft reports at one instant, before any fault."""

    latitude: float
    longitude: float
    altitude: float
    ground_speed: float
    course: float
    vertical_rate: float
    status: str
    airborne_seconds: float | None  # None on the ground
    id: str = ""


class Route:
    """The route flown at ``speed`` for about ``airborne_seconds``: its length and the point (f, l) at a distance
    along it."""

    def __init__(self, airborne_seconds: float, speed: float):
        legs = []
        for (f0, l0), (f1, l1) in zip(ROUTE, ROUTE[1:]):
            df, dl = f1 - f0, l1 - l0
            length = math.hypot(df, dl)
            legs.append((length, (df / length, dl / length)))
        # The signed turn at each inner point, left positive.
        turns = [math.atan2(a[0] * b[1] - a[1] * b[0], a[0] * b[0] + a[1] * b[1])
                 for (_, a), (_, b) in zip(legs, legs[1:])]

        def half(i: int) -> float:
            return math.tan(abs(turns[i]) / 2) if 0 <= i < len(turns) else 0.0

        p = sum(length for length, _ in legs)
        g = sum(2 * math.tan(abs(d) / 2) - abs(d) for d in turns)
        f = min(length / (half(i - 1) + half(i)) if half(i - 1) + half(i) else math.inf
                for i, (length, _) in enumerate(legs))
        # Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
        # otherwise the largest radius they hold.
        want, r0 = airborne_seconds * speed, speed / TURN_RATE
        k, r = (want + r0 * g) / p, r0
        if r0 > k * f:
            k = want / (p - f * g)
            r = k * f
        self.radius = r
        # A line is ("line", length, start, direction), an arc ("arc", length, centre, start angle, sign).
        self.segments = []
        cursor = (0.0, 0.0)
        for i, (_, a) in enumerate(legs):
            v = (ROUTE[i + 1][0] * k, ROUTE[i + 1][1] * k)
            t = r * half(i)
            t1 = (v[0] - a[0] * t, v[1] - a[1] * t)
            self.segments.append(("line", math.hypot(t1[0] - cursor[0], t1[1] - cursor[1]), cursor, a))
            if i == len(turns):
                break
            d, b = turns[i], legs[i + 1][1]
            sign = (d > 0) - (d < 0)
            c = (t1[0] - sign * a[1] * r, t1[1] + sign * a[0] * r)
            self.segments.append(("arc", r * abs(d), c, math.atan2(t1[1] - c[1], t1[0] - c[0]), sign))
            cursor = (v[0] + b[0] * t, v[1] + b[1] * t)
        self.length = sum(seg[1] for seg in self.segments)

    def at(self, s: float):
        """The point (f, l) at ``s`` metres along the route."""
        for n, seg in enumerate(self.segments):
            if s <= seg[1] or n == len(self.segments) - 1:
                if seg[0] == "line":
                    _, _, start, u = seg
                    return start[0] + u[0] * s, start[1] + u[1] * s
                _, _, c, start_angle, sign = seg
                th = start_angle + sign * s / self.radius
                return c[0] + self.radius * math.cos(th), c[1] + self.radius * math.sin(th)
            s -= seg[1]
        return 0.0, 0.0


class Circuit:
    """The flight as a function of the time since the first position, in seconds.

    It takes off from the airfield, flies the route and lands where it took off.
    """

    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.route = Route(args.minutes * 60, args.speed)
        self.airborne = self.route.length / args.speed
        self.climb = args.height / CLIMB_RATE
        # Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
        self.total = self.airborne + NOTICE_SECONDS

    def at(self, tau: float):
        """The point on the route ``tau`` seconds after take off."""
        a = self.args
        f, l = self.route.at(min(self.route.length, a.speed * tau))
        return destination(a.lat, a.lng, a.heading - math.degrees(math.atan2(l, f)), math.hypot(f, l))

    def sample(self, t: float) -> Sample:
        a = self.args
        if t > self.airborne:
            return Sample(a.lat, a.lng, a.elevation, 0, 0, 0, GROUNDED, None)
        tau = t
        lat, lng = self.at(tau)
        # The course looks one second ahead, or one second back at the end of the route.
        if tau + 1 <= self.airborne:
            (p_lat, p_lng), (n_lat, n_lng) = (lat, lng), self.at(tau + 1)
        else:
            (p_lat, p_lng), (n_lat, n_lng) = self.at(tau - 1), (lat, lng)
        if tau < self.climb:
            altitude, vertical_rate = a.elevation + CLIMB_RATE * tau, CLIMB_RATE
        elif tau > self.airborne - self.climb:
            altitude, vertical_rate = a.elevation + CLIMB_RATE * (self.airborne - tau), -CLIMB_RATE
        else:
            altitude, vertical_rate = a.elevation + a.height, 0
        return Sample(lat, lng, altitude, a.speed, bearing(p_lat, p_lng, n_lat, n_lng), vertical_rate, AIRBORNE, tau)


def apply_fault(fault: str | None, p: Sample, aircraft_id: str, t: float, circuit: Circuit) -> Sample:
    """One classic mistake, applied to what the aircraft reports (API specification 4.7)."""
    out = replace(p, id=aircraft_id)
    if fault == "knots":
        out.ground_speed *= 1.944
    if fault == "feet":
        out.altitude *= 3.281
    if fault == "ellipsoid":
        out.altitude += 45
    if fault == "fpm":
        out.vertical_rate *= 196.85
    if fault == "jump" and p.airborne_seconds and round(p.airborne_seconds) % 120 == 0:
        out.latitude, out.longitude = destination(p.latitude, p.longitude, 90, 2000)
    # A device that regenerates its id halfway keeps the new one until it is switched off.
    if fault == "new-id" and t > circuit.airborne / 2:
        out.id = f"{aircraft_id}-2"
    return out


def main() -> int:
    parser = argparse.ArgumentParser(description="Fly a demo circuit against the SafeSky Network API sandbox: "
                                                 "one complete flight from a real airfield, a local tour and a circuit. "
                                                 "The technical check scores it as a demo flight, never used for a submission.")
    parser.add_argument("--key", default=os.environ.get("SAFESKY_NETWORK_KEY"), help="a sandbox key, ssn_test_...")
    parser.add_argument("--lat", type=float, default=50.56814, help="airfield latitude, degrees (default: Baisy-Thy EBBY)")
    parser.add_argument("--lng", type=float, default=4.435219, help="airfield longitude, degrees")
    parser.add_argument("--elevation", type=float, default=160, help="airfield elevation, metres AMSL (above mean sea level)")
    parser.add_argument("--heading", type=float, default=250, help="take off and landing heading, degrees true")
    parser.add_argument("--height", type=float, default=400, help="height of the tour above the airfield, metres")
    parser.add_argument("--speed", type=float, default=30, help="ground speed in the air, metres per second")
    parser.add_argument("--minutes", type=float, default=16, help="time in the air, the route scaled to it")
    parser.add_argument("--interval", type=float, default=1, help="seconds between two positions (1 at least, 1 by default as in the air)")
    parser.add_argument("--id", default="demo-circuit-1", help="your identifier for the aircraft")
    parser.add_argument("--type", default="MOTORPLANE", help="aircraft type, for example GLIDER or PARA_GLIDER")
    parser.add_argument("--fault", choices=FAULTS, help="reproduce one classic mistake")
    parser.add_argument("--transport", default="udp", metavar="{udp,https}",
                        help="udp, as an app on board sends; https for a desk test")
    parser.add_argument("--layout", choices=("binary", "text"), default="binary", help="UDP layout")
    args = parser.parse_args()

    if args.transport == "auto":
        parser.error("--transport auto is retired: an app on board publishes over UDP only (the default); "
                     "https is for a desk test.")
    if args.transport not in ("udp", "https"):
        parser.error(f"argument --transport: invalid choice: '{args.transport}' (choose from 'udp', 'https')")
    if not args.key or not args.key.startswith("ssn_test_"):
        print("Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.", file=sys.stderr)
        return 2
    if args.interval < 1:
        print("--interval: 1 second at least, the cadence the API accepts per aircraft.", file=sys.stderr)
        return 2
    if args.speed <= 0 or args.minutes <= 0:
        print("--speed and --minutes: above 0.", file=sys.stderr)
        return 2

    circuit = Circuit(args)
    started_at = time.time()
    sent = 0
    fault_note = f', with the fault "{args.fault}"' if args.fault else ""
    with Client(args.key, transport=args.transport, udp_layout=args.layout) as client:
        print(f"Flying {round(circuit.airborne / 60)} minutes from {args.lat}, {args.lng} ({args.elevation:g} m) as {args.id} over "
              f"{args.transport.upper()}{' (' + args.layout + ')' if args.transport != 'https' else ''}{fault_note}.")
        step = 0
        while True:
            t = step * args.interval
            if t > circuit.total:
                break
            p = apply_fault(args.fault, circuit.sample(t), args.id, t, circuit)
            position = Position(id=p.id, latitude=p.latitude, longitude=p.longitude, altitude=round(p.altitude),
                                ground_speed=round(p.ground_speed, 1), course=round(p.course, 1),
                                aircraft_type=args.type, status=p.status, vertical_rate=round(p.vertical_rate, 1),
                                call_sign=CALL_SIGN, last_update=int(time.time()))
            try:
                result = client.send_position(position, transport=args.transport)
            except RefusedError as e:
                print(f"Refused: {e.reason} ({e.refusal.field}): {e.refusal.message}", file=sys.stderr)
                return 1
            sent += 1
            nearest = min((a for a in result.traffic if a.distance is not None), key=lambda a: a.distance,
                          default=None)
            link = result.link.state.value if result.link else "unknown"
            state = f"no answer (link {link})" if result.accepted is None else f"{len(result.traffic)} aircraft around"
            if nearest is not None:
                state += f", nearest {nearest.call_sign or nearest.id} at {nearest.distance / 1000:.1f} km"
            print(f"{time.strftime('%H:%M:%S')} {position.status.lower():8} {position.latitude:.5f} "
                  f"{position.longitude:.5f} {position.altitude} m {state}")
            # Stay on the planned clock, whatever a request took.
            step += 1
            wait = started_at + step * args.interval - time.time()
            if wait > 0:
                time.sleep(wait)
    print(f"Landed after {sent} positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
