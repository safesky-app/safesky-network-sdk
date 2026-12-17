"""Builds network-api-vectors.json, the shared test vectors of the SafeSky Network API (API specification 4.7).

The signing part comes unchanged from the server's first vectors (tracker-api, safesky-network-api,
src/test/resources/ss-hmac-vectors.json) and is checked here before anything is written. The datagram and
reply part is produced by the Python library and checked by the server's tests (UdpVectorsTest), so two
independent implementations agree on every byte.

    python3 sdk/test-vectors/generate.py
"""

from __future__ import annotations

import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "python", "src"))

from safesky_network import _codec, _signing  # noqa: E402
from safesky_network.models import Advisory, Position, Refusal, TrafficItem  # noqa: E402

OUT = os.path.join(HERE, "network-api-vectors.json")

# The signing vectors, as first published by the server.
SIGNING = {
    "key": "ssn_test_0123456789abcdef0123456789abcdef0123456789abcdef",
    "kid": "fWboXdH0x-xVeLTmM_AOvw",
    "http_key_hex": "589fc9783567fed5f04bf3034143033023f83ddb79162affd3d4ae4123ac34dd",
    "udp_key_hex": "6f200e082f617d51234fa431597c7424ec51240d7c26a4a5f1426cb48214e166",
    "body": None,  # filled from the server file below
    "host": "localhost:8090",
    "date": "2026-11-15T12:00:00.000Z",
    "nonce": "7d2c3b0e-6c3a-4a5e-9d1f-2b4c6d8e0f13",
    "method": "POST",
    "path": "/v1/positions",
    "query": "radius=20000",
    "canonical_request": None,
    "http_signature": "DmaExHQB74K0LTlugwD6198Zm7kVRk6+2QvxPv6YkqE=",
    "udp_signature": "B352OhDPXa3mH9JvL_07ag",
}


def server_vectors() -> dict:
    path = os.path.join(HERE, "..", "..", "reference", "tracker-api-network-api", "safesky-network-api", "src", "test",
                        "resources", "ss-hmac-vectors.json")
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def check_signing(v: dict) -> None:
    key = v["key"]
    assert _signing.derive_kid(key) == v["kid"], "kid"
    assert _signing.derive_key(key, _signing.INFO_HTTP).hex() == v["http_key_hex"], "http key"
    assert _signing.derive_key(key, _signing.INFO_UDP).hex() == v["udp_key_hex"], "udp key"
    body = v["body"].encode("utf-8")
    canonical = _signing.canonical_request(v["method"], v["path"], v["query"], v["host"], v["date"], v["nonce"], body)
    assert canonical == v["canonical_request"], "canonical request"
    assert _signing.sign_http(_signing.derive_key(key, _signing.INFO_HTTP), canonical) == v["http_signature"], "http"
    assert _signing.b64url(_signing.sign_udp(_signing.derive_key(key, _signing.INFO_UDP), body)) == v["udp_signature"]


def position_json(p: Position) -> dict:
    return {k: v for k, v in p.__dict__.items() if v is not None}


def item_json(t: TrafficItem) -> dict:
    d = {k: v for k, v in t.__dict__.items() if v is not None}
    if t.advisory is not None:
        d["advisory"] = {k: v for k, v in t.advisory.__dict__.items() if v is not None}
    return d


def main() -> None:
    server = server_vectors()
    v = dict(SIGNING)
    v["body"] = server["body"]
    v["canonical_request"] = server["canonical_request"]
    for name, value in SIGNING.items():
        if value is not None:
            assert server[name] == value, f"server vector {name} changed"
    check_signing(v)

    key = v["key"]
    udp_key = _signing.derive_key(key, _signing.INFO_UDP)

    full = Position(id="OO-ABC", latitude=50.6943, longitude=4.3907, altitude=450, last_update=1763200000,
                    ground_speed=42, course=270, aircraft_type="MOTORPLANE", status="AIRBORNE", vertical_rate=-1.5,
                    call_sign="OO-ABC", rf_ids=["4B1A2C"], accuracy=5, altitude_accuracy=10)
    minimal = Position(id="pilot-7", latitude=-33.8688, longitude=151.2093, altitude=-12.4, last_update=1763200001,
                       ground_speed=0, course=0, aircraft_type="PARA_GLIDER", status="GROUNDED")

    datagrams = []
    for name, p in (("full", full), ("minimal", minimal)):
        text = _codec.text_payload(p)
        binary = _codec.binary_payload(p)
        datagrams.append({
            "name": name,
            "position": position_json(p),
            "text_payload": text.decode("ascii"),
            "text_signature": _signing.b64url(_signing.sign_udp(udp_key, text)),
            "text_datagram": _codec.text_datagram(key, p).decode("ascii"),
            "binary_payload_hex": binary.hex(),
            "binary_signature_hex": _signing.sign_udp(udp_key, binary).hex(),
            "binary_datagram_hex": _codec.binary_datagram(key, p).hex(),
        })

    items = [
        TrafficItem(id="SN53B2FC82B0", latitude=50.7, longitude=4.4, altitude=500, last_update=1763200000,
                    ground_speed=30, course=90, aircraft_type="GLIDER", status="AIRBORNE", vertical_rate=2,
                    call_sign="D-1234", transponder_type="FLARM", distance=1200),
        TrafficItem(id="4B1A2C", latitude=50.6812345, longitude=4.3501234, altitude=-5, last_update=1763199990,
                    ground_speed=0, course=0, aircraft_type="PARA_GLIDER", status="GROUNDED"),
    ]
    refusal = Refusal(status=422, reason="units", field="altitude",
                      message="Altitude is in metres above mean sea level, between -500 and 15000.")

    v["udp_datagrams"] = datagrams
    v["binary_reply"] = {"index": 1, "total": 2, "items": [item_json(t) for t in items],
                         "hex": _codec.encode_binary_reply(1, 2, items).hex()}
    v["binary_refusal"] = {"status": refusal.status, "reason": refusal.reason, "field": refusal.field,
                           "message": refusal.message, "hex": _codec.encode_binary_refusal(refusal).hex()}
    rows = _codec.text_reply_rows(items)
    v["text_reply"] = {"datagram": "SSN1 OK 1/2\n" + json.dumps(rows, separators=(",", ":")),
                       "items": [item_json(t) for t in items]}

    # An advisory between two aircraft, with its radius (flag 0x10 in SSN2, a fourteenth element in SSN1,
    # specification 4.9 and 5.2): a reader that skips the radius misreads the aircraft after it.
    advisory_items = [
        items[0],
        TrafficItem(id="SA0F1E2D3C4B", latitude=50.71, longitude=4.42, altitude=120, last_update=1763199995,
                    ground_speed=0, course=0, aircraft_type="UAV", status="AIRBORNE", call_sign="Bridge",
                    transponder_type="ADVISORY", distance=2500, advisory=Advisory(radius=450)),
        TrafficItem(id="3C6544", latitude=50.69, longitude=4.38, altitude=900, last_update=1763199998,
                    ground_speed=55, course=180, aircraft_type="MOTORPLANE", status="AIRBORNE", vertical_rate=-1,
                    call_sign="OO-XYZ", transponder_type="ADSB", distance=700),
    ]
    v["binary_advisory_reply"] = {"index": 1, "total": 1, "items": [item_json(t) for t in advisory_items],
                                  "hex": _codec.encode_binary_reply(1, 1, advisory_items).hex()}
    v["text_advisory_reply"] = {
        "datagram": "SSN1 OK 1/1\n" + json.dumps(_codec.text_reply_rows(advisory_items), separators=(",", ":")),
        "items": [item_json(t) for t in advisory_items]}

    # Both replies decode back to the items, radius included.
    for raw in (bytes.fromhex(v["binary_advisory_reply"]["hex"]), v["text_advisory_reply"]["datagram"].encode()):
        decoded = _codec.decode_reply(raw).items
        assert [item_json(t) for t in decoded] == [item_json(t) for t in advisory_items], raw[:4]
    v["text_refusal"] = {"datagram": "SSN1 ERR\n" + json.dumps({"reason": refusal.reason, "field": refusal.field,
                                                               "message": refusal.message}, separators=(",", ":"))}

    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(v, f, indent=2, ensure_ascii=True)
        f.write("\n")
    print("wrote", OUT)


if __name__ == "__main__":
    main()
