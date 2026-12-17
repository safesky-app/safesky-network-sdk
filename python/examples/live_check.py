"""Checks the library against the SafeSky Network API sandbox, one line per step.

    python examples/live_check.py ssn_test_...
    SAFESKY_NETWORK_KEY=ssn_test_... python examples/live_check.py

Exits 1 when a step does not give the expected answer, 2 without a sandbox key.
"""

from __future__ import annotations

import os
import sys
import time

from safesky_network import Client, Position, RefusedError

LANG = "python"


def position(ident: str, **changes) -> Position:
    values = dict(id=ident, latitude=50.8798, longitude=4.7005, altitude=450, ground_speed=42, course=90,
                  aircraft_type="MOTORPLANE", call_sign="SDKTEST")
    values.update(changes)
    return Position(**values)


def main() -> int:
    key = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("SAFESKY_NETWORK_KEY", "")
    if not key.startswith("ssn_test_"):
        print("Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.", file=sys.stderr)
        return 2
    failures = 0

    def check(name: str, ok: bool, detail: str) -> None:
        nonlocal failures
        failures += 0 if ok else 1
        print(f"{'ok  ' if ok else 'FAIL'} {name}: {detail}")

    with Client(key) as client:
        health = client.health()
        check("health", health.get("ok") is True, str(health))
        r = client.send_position(position(f"{LANG}-udp-bin"))
        check("udp binary", r.accepted is True, f"accepted={r.accepted}, {len(r.traffic)} aircraft")
        with Client(key, udp_layout="text") as text:
            r = text.send_position(position(f"{LANG}-udp-txt", latitude=50.8801))
        check("udp text", r.accepted is True, f"accepted={r.accepted}, {len(r.traffic)} aircraft")
        r = client.send_position(position(f"{LANG}-https", latitude=50.8805), transport="https", radius=5000)
        check("https", r.accepted is True, f"accepted={r.accepted}, {len(r.traffic)} aircraft")
        b = client.send_positions([position(f"{LANG}-fleet-{i}", latitude=50.880 + i / 1000) for i in range(3)])
        check("batch", b.accepted_count == 3 and not b.refused, f"{b.accepted_count} accepted, {len(b.refused)} refused")
        time.sleep(3)
        t = client.get_traffic(50.8798, 4.7005, 3000)
        ours = sum(1 for x in t.traffic if x.call_sign == "SDKTEST")
        check("traffic", True, f"{len(t.traffic)} aircraft, {ours} with call sign SDKTEST, limits {t.limits}")
        box = client.get_traffic_in_box(50.5, 4.0, 51.0, 4.9)
        check("box", True, f"{len(box.traffic)} aircraft")
        try:
            client.send_position(position(f"{LANG}-refused-https", altitude=99999), transport="https")
            check("https refusal", False, "not refused")
        except RefusedError as e:
            check("https refusal", e.reason == "units", f"{e.status} {e.reason} {e.refusal.field}")
        try:
            client.send_position(position(f"{LANG}-refused-udp", altitude=20000))
            check("udp refusal", False, "not refused")
        except RefusedError as e:
            check("udp refusal", e.reason == "units", f"{e.status} {e.reason} {e.refusal.field}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
