"""The client against local stand ins that verify signatures as the API does."""

import gzip
import json
import socket
import threading
import time
import unittest
import unittest.mock
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from safesky_network import Client, Position, RateLimitedError, RefusedError, TransportError
from safesky_network import _codec, _signing
from safesky_network.models import Advisory, Refusal, TrafficItem

KEY = "ssn_test_unittest0000000000000000000000000000000000"
OTHER = TrafficItem(id="SN0123456789", latitude=50.7, longitude=4.4, altitude=600, last_update=1763200000,
                    ground_speed=30, course=90, aircraft_type="GLIDER", status="AIRBORNE", distance=1500)
# An advisory as a UDP reply carries it: among the items, told apart by its transponder type, without its area.
ADVISORY_ITEM = TrafficItem(id="SA0123456789", latitude=50.84, longitude=4.35, altitude=120, last_update=1763200000,
                            ground_speed=None, course=None, aircraft_type="UAV", status="AIRBORNE",
                            call_sign="Bridge inspection", transponder_type="ADVISORY", distance=900)
AREA = {"type": "Polygon", "coordinates": [[[4.35, 50.84], [4.36, 50.84], [4.36, 50.85], [4.35, 50.84]]]}
# The same advisory as the HTTPS answer carries it, with its `advisory` object (specification 4.9).
ADVISORY_JSON = {**{k: v for k, v in ADVISORY_ITEM.__dict__.items() if v is not None},
                 "advisory": {"radius": 450, "remarks": "Inspection of the bridge, 2 drones", "area": AREA}}


def position(ident="unit-1", **kw):
    p = dict(id=ident, latitude=50.6943, longitude=4.3907, altitude=450, ground_speed=42, course=270,
             aircraft_type="MOTORPLANE")
    p.update(kw)
    return Position(**p)


class FakeApi(BaseHTTPRequestHandler):
    """Verifies SS-HMAC like the server, then answers from the scenario of the test."""

    scenario = []  # list of (status, headers, body) answered in turn, the last one repeats
    seen = []
    nonces = set()

    def log_message(self, *args):
        pass

    def _handle(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        url = urlsplit(self.path)
        canonical = _signing.canonical_request(self.command, url.path, url.query, self.headers["Host"],
                                               self.headers["X-SS-Date"], self.headers["X-SS-Nonce"], body)
        expected = _signing.sign_http(_signing.derive_key(KEY, _signing.INFO_HTTP), canonical)
        ok = (f"Signature={expected}" in self.headers["Authorization"]
              and f"Credential={_signing.derive_kid(KEY)}/v1" in self.headers["Authorization"]
              and self.headers["X-SS-Nonce"] not in FakeApi.nonces)
        FakeApi.nonces.add(self.headers["X-SS-Nonce"])
        decoded = gzip.decompress(body) if self.headers.get("Content-Encoding") == "gzip" else body
        FakeApi.seen.append({"method": self.command, "path": url.path, "query": url.query,
                             "gzip": self.headers.get("Content-Encoding") == "gzip",
                             "user_agent": self.headers.get("User-Agent"),
                             "json": json.loads(decoded) if decoded else None})
        if not ok:
            status, headers, answer = 401, {}, {"reason": "signature", "field": None, "message": "bad signature"}
        else:
            index = min(len(FakeApi.seen) - 1, len(FakeApi.scenario) - 1)
            status, headers, answer = FakeApi.scenario[index]
            if callable(answer):
                answer = answer(FakeApi.seen[-1]["json"])
        data = json.dumps(answer).encode("utf-8")
        self.send_response(status)
        for name, value in headers.items():
            self.send_header(name, value)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = _handle
    do_POST = _handle


class FakeUdp(threading.Thread):
    """Verifies the UDP signature and replies with two datagrams, as the API cuts long replies."""

    def __init__(self):
        super().__init__(daemon=True)
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("127.0.0.1", 0))
        self.port = self.sock.getsockname()[1]
        self.received = []
        self.mode = "reply"

    def run(self):
        udp_key = _signing.derive_key(KEY, _signing.INFO_UDP)
        while True:
            try:
                data, address = self.sock.recvfrom(65535)
            except OSError:
                return
            self.received.append(data)
            if self.mode == "silent":
                continue
            if data[:4] == b"SSN2":
                payload, signature = data[36:], data[20:36]
                if _signing.sign_udp(udp_key, payload) != signature:
                    continue
                if self.mode == "refuse":
                    self.sock.sendto(_codec.encode_binary_refusal(Refusal(422, "units", "altitude", "metres")), address)
                    continue
                if self.mode == "advisory":
                    # An advisory among the aircraft, in the second datagram, as the API cuts long replies.
                    self.sock.sendto(_codec.encode_binary_reply(1, 2, [OTHER]), address)
                    self.sock.sendto(_codec.encode_binary_reply(2, 2, [ADVISORY_ITEM, OTHER]), address)
                    continue
                for i in (1, 2):
                    self.sock.sendto(_codec.encode_binary_reply(i, 2, [OTHER]), address)
            else:
                head, _, payload = data.partition(b"\n")
                _, kid, signature = head.decode().split()
                if _signing.b64url(_signing.sign_udp(udp_key, payload)) != signature:
                    continue
                row = [OTHER.id, OTHER.latitude, OTHER.longitude, OTHER.altitude, OTHER.last_update, 30, 90, 1, "A",
                       None, None, None, 1500]
                self.sock.sendto(b"SSN1 OK 1/1\n" + json.dumps([row]).encode(), address)


class ClientTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.http = ThreadingHTTPServer(("127.0.0.1", 0), FakeApi)
        threading.Thread(target=cls.http.serve_forever, daemon=True).start()
        cls.base_url = f"http://127.0.0.1:{cls.http.server_address[1]}"
        cls.udp = FakeUdp()
        cls.udp.start()

    @classmethod
    def tearDownClass(cls):
        cls.http.shutdown()
        cls.udp.sock.close()

    def setUp(self):
        FakeApi.seen = []
        FakeApi.scenario = [(200, {}, {"accepted": True, "traffic": [OTHER.__dict__]})]
        self.udp.mode = "reply"
        self.udp.received.clear()
        self.client = Client(KEY, base_url=self.base_url, udp_address=("127.0.0.1", self.udp.port),
                             udp_reply_timeout=0.5, min_interval=0.2)

    def tearDown(self):
        self.client.close()

    def test_key_prefix_picks_the_addresses(self):
        self.assertEqual("https://sandbox-api.safesky-network.com", Client(KEY).base_url)
        self.assertEqual(("udp.safesky-network.com", 52100), Client("ssn_live_x").udp_address)
        with self.assertRaises(ValueError):
            Client("sk_live_enterprise")

    def test_https_position_is_signed_and_returns_traffic(self):
        result = self.client.send_position(position(), transport="https", radius=5000)
        self.assertTrue(result.accepted)
        self.assertEqual("SN0123456789", result.traffic[0].id)
        self.assertEqual("radius=5000", FakeApi.seen[0]["query"])
        self.assertEqual("MOTORPLANE", FakeApi.seen[0]["json"]["aircraft_type"])
        self.assertIsInstance(FakeApi.seen[0]["json"]["last_update"], int)
        self.assertEqual("safesky-network-python/0.3.1", FakeApi.seen[0]["user_agent"])

    def test_a_refusal_raises_with_its_reason_and_is_not_retried(self):
        FakeApi.scenario = [(422, {}, {"reason": "units", "field": "altitude", "message": "metres AMSL"})]
        with self.assertRaises(RefusedError) as ctx:
            self.client.send_position(position(), transport="https")
        self.assertEqual(("units", 422), (ctx.exception.reason, ctx.exception.status))
        self.assertEqual(1, len(FakeApi.seen))

    def test_429_waits_as_asked_then_succeeds_with_a_new_nonce(self):
        FakeApi.scenario = [(429, {"Retry-After": "1"}, {"reason": "rate", "field": None, "message": "slow down"}),
                            (200, {}, {"traffic": [], "limits": {"max_radius": 50000}})]
        started = time.monotonic()
        result = self.client.get_traffic(50.69, 4.39, 3000)
        self.assertGreaterEqual(time.monotonic() - started, 1.0)
        self.assertEqual(2, len(FakeApi.seen))
        self.assertEqual(50000, result.limits["max_radius"])

    def test_429_that_persists_raises_rate_limited(self):
        FakeApi.scenario = [(429, {"Retry-After": "0"}, {"reason": "rate", "field": None, "message": "slow down"})]
        with self.assertRaises(RateLimitedError):
            self.client.get_traffic(50.69, 4.39)
        self.assertEqual(self.client.max_retries + 1, len(FakeApi.seen))

    def test_503_is_retried_then_a_persistent_504_is_a_transport_error(self):
        self.client.max_retries = 1
        FakeApi.scenario = [(503, {}, {}), (200, {}, {"traffic": [], "limits": {}})]
        with unittest.mock.patch("time.sleep"):
            self.client.get_traffic(50.69, 4.39)
        self.assertEqual(2, len(FakeApi.seen))
        FakeApi.seen = []
        FakeApi.scenario = [(504, {}, {})]
        with unittest.mock.patch("time.sleep"), self.assertRaises(TransportError):
            self.client.get_traffic(50.69, 4.39)
        self.assertEqual(2, len(FakeApi.seen))

    def test_box_query(self):
        FakeApi.scenario = [(200, {}, {"traffic": [], "limits": {}})]
        self.client.get_traffic_in_box(50.6, 4.3, 50.9, 4.6)
        self.assertEqual("bbox=4.3,50.6,4.6,50.9", FakeApi.seen[0]["query"])

    def test_https_advisories_come_apart_with_their_area(self):
        FakeApi.scenario = [(200, {}, {"accepted": True, "traffic": [OTHER.__dict__], "advisories": [ADVISORY_JSON]}),
                            (200, {}, {"traffic": [OTHER.__dict__], "advisories": [ADVISORY_JSON], "limits": {}})]
        result = self.client.send_position(position(), transport="https")
        self.assertEqual(["SN0123456789"], [t.id for t in result.traffic])
        self.assertIsNone(result.traffic[0].advisory)
        self.assertEqual(["SA0123456789"], [a.id for a in result.advisories])
        advisory = result.advisories[0]
        self.assertTrue(advisory.is_advisory)
        self.assertEqual("UAV", advisory.aircraft_type)
        self.assertEqual(Advisory(radius=450, remarks="Inspection of the bridge, 2 drones", area=AREA), advisory.advisory)
        self.assertEqual("Polygon", advisory.advisory.area["type"])
        traffic = self.client.get_traffic(50.69, 4.39, 3000)
        self.assertEqual(["SN0123456789"], [t.id for t in traffic.traffic])
        self.assertEqual(450, traffic.advisories[0].advisory.radius)

    def test_an_older_server_mixing_advisories_into_traffic_gives_the_same_shape(self):
        mixed = dict(ADVISORY_JSON, transponder_type="Advisory")  # the type is compared whatever its case
        FakeApi.scenario = [(200, {}, {"accepted": True, "traffic": [mixed, OTHER.__dict__]}),
                            (200, {}, {"traffic": [OTHER.__dict__, mixed], "limits": {}})]
        result = self.client.send_position(position(), transport="https")
        self.assertEqual(["SN0123456789"], [t.id for t in result.traffic])
        self.assertEqual(["SA0123456789"], [a.id for a in result.advisories])
        self.assertEqual(450, result.advisories[0].advisory.radius)
        traffic = self.client.get_traffic(50.69, 4.39, 3000)
        self.assertEqual(["SN0123456789"], [t.id for t in traffic.traffic])
        self.assertEqual(["SA0123456789"], [a.id for a in traffic.advisories])
        self.assertEqual("Inspection of the bridge, 2 drones", traffic.advisories[0].advisory.remarks)

    def test_own_ids_stay_out_of_a_traffic_query(self):
        FakeApi.scenario = [(200, {}, {"traffic": [], "limits": {}}), (200, {}, {"traffic": [], "limits": {}})]
        self.client.get_traffic(50.69, 4.39, 3000, ids=["OO-ABC"])
        self.assertEqual("lat=50.69&lng=4.39&radius=3000&id=OO-ABC", FakeApi.seen[0]["query"])
        self.client.get_traffic_in_box(50.6, 4.3, 50.9, 4.6, ids=["OO-ABC", "OO-DEF"])
        self.assertEqual("bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF", FakeApi.seen[1]["query"])
        with self.assertRaises(ValueError):
            self.client.get_traffic(50.69, 4.39, ids=[f"A{i}" for i in range(51)])
        with self.assertRaises(ValueError):
            self.client.get_traffic(50.69, 4.39, ids=["has,comma"])
        self.assertEqual(2, len(FakeApi.seen))

    def test_large_batch_is_gzipped_and_split_by_500(self):
        def answer(body):
            return {"accepted": True, "accepted_count": len(body) - 1,
                    "refused": [{"index": 0, "id": body[0]["id"], "reason": "cadence", "field": None, "message": ""}]}
        FakeApi.scenario = [(200, {}, answer)]
        positions = [position(f"fleet-{i}") for i in range(620)]
        result = self.client.send_positions(positions)
        self.assertEqual([500, 120], [len(s["json"]) for s in FakeApi.seen])
        self.assertTrue(all(s["gzip"] for s in FakeApi.seen))
        self.assertEqual(618, result.accepted_count)
        self.assertEqual([0, 500], [r["index"] for r in result.refused])

    def test_udp_binary_collects_every_reply_datagram(self):
        result = self.client.send_position(position())
        self.assertTrue(result.accepted)
        self.assertEqual(2, len(result.traffic))
        self.assertEqual(b"SSN2", self.udp.received[0][:4])
        self.assertEqual(1500, result.traffic[0].distance)

    def test_udp_text_layout(self):
        client = Client(KEY, udp_layout="text", udp_address=("127.0.0.1", self.udp.port), udp_reply_timeout=0.5)
        try:
            result = client.send_position(position("text-1"))
        finally:
            client.close()
        self.assertTrue(result.accepted)
        self.assertEqual("GLIDER", result.traffic[0].aircraft_type)
        self.assertTrue(self.udp.received[0].startswith(b"SSN1 "))

    def test_udp_advisories_come_apart_and_are_replayed_for_a_skipped_position(self):
        self.udp.mode = "advisory"
        result = self.client.send_position(position("adv-1"))
        self.assertTrue(result.accepted)
        self.assertEqual(["SN0123456789", "SN0123456789"], [t.id for t in result.traffic])
        self.assertEqual(["SA0123456789"], [a.id for a in result.advisories])
        self.assertEqual("ADVISORY", result.advisories[0].transponder_type)
        self.assertIsNone(result.advisories[0].advisory)  # the datagram carries no area
        self.assertEqual(900, result.advisories[0].distance)
        again = self.client.send_position(position("adv-1"))
        self.assertTrue(again.skipped)
        self.assertEqual(result.traffic, again.traffic)
        self.assertEqual(result.advisories, again.advisories)

    def test_udp_silence_is_not_an_error(self):
        self.udp.mode = "silent"
        result = self.client.send_position(position("quiet-1"))
        self.assertIsNone(result.accepted)
        self.assertEqual([], result.traffic)

    def test_udp_refusal_raises(self):
        self.udp.mode = "refuse"
        with self.assertRaises(RefusedError) as ctx:
            self.client.send_position(position("refused-1"))
        self.assertEqual("units", ctx.exception.reason)

    def test_positions_faster_than_the_cadence_are_not_sent(self):
        first = self.client.send_position(position("fast-1"))
        second = self.client.send_position(position("fast-1"))
        self.assertFalse(first.skipped)
        self.assertTrue(second.skipped)
        self.assertEqual(first.traffic, second.traffic)
        self.assertEqual(1, len(self.udp.received))
        time.sleep(1.05)  # last_update must move on by a second as well
        self.assertFalse(self.client.send_position(position("fast-1")).skipped)

    def test_types_the_api_refuses_are_caught_before_sending(self):
        position("drone-1", aircraft_type="UAV").validate()  # a drone sends its position like any other aircraft
        for kind in ("MILITARY", "STATIC_OBJECT", "SLACKLINE"):
            with self.assertRaises(ValueError):
                self.client.send_position(position(aircraft_type=kind))
        self.assertEqual([], self.udp.received)


if __name__ == "__main__":
    unittest.main()
