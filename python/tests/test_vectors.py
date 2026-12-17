"""The shared test vectors (API specification 4.7): every library and the server pass the same file."""

import json
import os
import unittest

from safesky_network import _codec, _signing
from safesky_network.models import Advisory, Position, TrafficItem

VECTORS = os.path.join(os.path.dirname(__file__), "..", "..", "test-vectors", "network-api-vectors.json")


def load():
    with open(VECTORS, encoding="utf-8") as f:
        return json.load(f)


class SigningVectors(unittest.TestCase):
    v = load()

    def test_kid_and_keys(self):
        self.assertEqual(self.v["kid"], _signing.derive_kid(self.v["key"]))
        self.assertEqual(self.v["http_key_hex"], _signing.derive_key(self.v["key"], _signing.INFO_HTTP).hex())
        self.assertEqual(self.v["udp_key_hex"], _signing.derive_key(self.v["key"], _signing.INFO_UDP).hex())

    def test_canonical_request_and_http_signature(self):
        v = self.v
        canonical = _signing.canonical_request(v["method"], v["path"], v["query"], v["host"], v["date"], v["nonce"],
                                               v["body"].encode("utf-8"))
        self.assertEqual(v["canonical_request"], canonical)
        self.assertEqual(v["http_signature"], _signing.sign_http(_signing.derive_key(v["key"], _signing.INFO_HTTP),
                                                                 canonical))

    def test_udp_signature(self):
        v = self.v
        signature = _signing.sign_udp(_signing.derive_key(v["key"], _signing.INFO_UDP), v["body"].encode("utf-8"))
        self.assertEqual(v["udp_signature"], _signing.b64url(signature))

    def test_query_is_sorted_as_raw_strings(self):
        self.assertEqual("a=2&b=1&lat=50", _signing.canonical_query("lat=50&b=1&a=2"))
        self.assertEqual("", _signing.canonical_query(""))


class DatagramVectors(unittest.TestCase):
    v = load()

    def test_text_and_binary_datagrams(self):
        for d in self.v["udp_datagrams"]:
            p = Position(**d["position"])
            with self.subTest(d["name"]):
                self.assertEqual(d["text_payload"], _codec.text_payload(p).decode("ascii"))
                self.assertEqual(d["text_datagram"], _codec.text_datagram(self.v["key"], p).decode("ascii"))
                self.assertEqual(d["binary_payload_hex"], _codec.binary_payload(p).hex())
                self.assertEqual(d["binary_datagram_hex"], _codec.binary_datagram(self.v["key"], p).hex())

    def test_binary_reply_decodes(self):
        r = self.v["binary_reply"]
        reply = _codec.decode_reply(bytes.fromhex(r["hex"]))
        self.assertEqual((r["index"], r["total"]), (reply.index, reply.total))
        for expected, got in zip(r["items"], reply.items):
            self.assertEqual(TrafficItem(**expected), got)

    def test_binary_refusal_decodes(self):
        r = self.v["binary_refusal"]
        refusal = _codec.decode_reply(bytes.fromhex(r["hex"])).refusal
        self.assertEqual((r["status"], r["reason"], r["field"], r["message"]),
                         (refusal.status, refusal.reason, refusal.field, refusal.message))

    def test_text_reply_and_refusal_decode(self):
        reply = _codec.decode_reply(self.v["text_reply"]["datagram"].encode("utf-8"))
        self.assertEqual((1, 2), (reply.index, reply.total))
        for expected, got in zip(self.v["text_reply"]["items"], reply.items):
            self.assertEqual(TrafficItem(**expected), got)
        refusal = _codec.decode_reply(self.v["text_refusal"]["datagram"].encode("utf-8")).refusal
        self.assertEqual(("units", "altitude"), (refusal.reason, refusal.field))


    def test_advisory_radius_decodes_in_both_layouts(self):
        # An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1):
        # the advisory gets it, and the aircraft after it is read whole.
        for name in ("binary_advisory_reply", "text_advisory_reply"):
            r = self.v[name]
            raw = bytes.fromhex(r["hex"]) if "hex" in r else r["datagram"].encode("utf-8")
            reply = _codec.decode_reply(raw)
            with self.subTest(name):
                self.assertEqual(len(r["items"]), len(reply.items))
                for expected, got in zip(r["items"], reply.items):
                    expected = dict(expected)
                    advisory = expected.pop("advisory", None)
                    self.assertEqual(TrafficItem(**expected, advisory=Advisory(**advisory) if advisory else None), got)
                self.assertEqual(450, reply.items[1].advisory.radius)
                self.assertIsNone(reply.items[2].advisory)
                self.assertEqual("OO-XYZ", reply.items[2].call_sign)


class TypeCodes(unittest.TestCase):
    def test_codes_are_frozen(self):
        self.assertEqual(7, _codec.type_code("MOTORPLANE"))
        self.assertEqual(14, _codec.type_code("THREE_AXES_LIGHT_PLANE"))
        self.assertEqual(18, _codec.type_code("SLACKLINE"))
        self.assertEqual("UNKNOWN", _codec.type_name(200))


if __name__ == "__main__":
    unittest.main()
