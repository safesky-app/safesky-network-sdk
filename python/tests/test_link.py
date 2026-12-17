"""The shared link scenarios of sdk/README.md (S1 to S14), against a fake transport and a fake clock: no test
sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send on a
Python socket never blocks."""

import errno
import socket
import threading
import time
import unittest

from safesky_network import Client, LinkObserver, LinkState, LinkSupervisionOptions, Position, RefusedError, \
    TransportError
from safesky_network import _codec
from safesky_network.link import UdpTransport, UdpTransportFailure
from safesky_network.models import Refusal, TrafficItem

KEY = "ssn_test_unittest0000000000000000000000000000000000"
OTHER = TrafficItem(id="SN0123456789", latitude=50.7, longitude=4.4, altitude=600, last_update=1763200000,
                    ground_speed=30, course=90, aircraft_type="GLIDER", status="AIRBORNE", distance=1500)


class FakeLink:
    """The fake link: makes the transports, scripts them, counts the opens and gives a new local port each time.
    A behaviour is a string, or ("refuse", Refusal), or ("hold", seconds); the last one repeats."""

    def __init__(self):
        self.script = ["reply"]
        self.transports = []
        self.sent = []
        self.open_fails = False
        self.open_hangs = 0.0
        self._lock = threading.Lock()

    @property
    def opens(self):
        return len(self.transports)

    def set(self, *behaviours):
        with self._lock:
            self.script = list(behaviours)

    def next(self):
        with self._lock:
            return self.script.pop(0) if len(self.script) > 1 else self.script[0]

    def make(self, address):
        with self._lock:
            transport = FakeTransport(self, 40000 + len(self.transports) + 1)
            self.transports.append(transport)
            return transport


class FakeTransport(UdpTransport):
    def __init__(self, link, port):
        self.link = link
        self.port = port
        self.mailbox = []
        self.closes = 0

    def open(self):
        if self.link.open_fails:
            raise OSError(errno.ENETUNREACH, "Network is unreachable")
        if self.link.open_hangs:
            time.sleep(self.link.open_hangs)

    def send(self, datagram):
        self.link.sent.append(datagram)
        behaviour = self.link.next()
        kind = behaviour[0] if isinstance(behaviour, tuple) else behaviour
        if kind == "reply":
            self.mailbox.append(_codec.encode_binary_reply(1, 1, [OTHER]))
        elif kind == "silent":
            pass
        elif kind == "refuse":
            self.mailbox.append(_codec.encode_binary_refusal(behaviour[1]))
        elif kind == "offline":
            raise OSError(errno.ENETUNREACH, "Network is unreachable")
        elif kind == "dead":
            raise OSError(errno.EBADF, "Bad file descriptor")
        elif kind == "other":
            raise OSError(errno.EACCES, "Permission denied")
        elif kind == "hold":
            time.sleep(behaviour[1])
            raise OSError(errno.ENETUNREACH, "Network is unreachable")

    def receive(self, timeout):
        return self.mailbox.pop(0) if self.mailbox else None

    def drain(self):
        self.mailbox.clear()

    def close(self):
        self.closes += 1


class FakeClock:
    def __init__(self):
        self.now = 1_000_000.0

    def advance(self, seconds):
        self.now += seconds


class LinkTests(unittest.TestCase):
    def setUp(self):
        self.link = FakeLink()
        self.clock = FakeClock()
        self.states = []
        self.warnings = []
        self.tick = 0
        self.client = Client(KEY, udp_address=("udp.test", 52100), min_interval=0.0,
                             link_supervision=LinkSupervisionOptions(rebind_timeout=0.05))
        self.client._use_test_hooks(lambda: self.clock.now, self.link.make, lambda _: 0.5)
        self.client.set_link_observer(LinkObserver(state_changed=self.states.append, warning=self.warnings.append))

    def tearDown(self):
        self.client.close()

    def fix(self, ident="link-1"):
        """A position of the same aircraft with a fix one second newer than the previous one."""
        self.tick += 1
        return Position(id=ident, latitude=50.6943, longitude=4.3907, altitude=450, ground_speed=42, course=270,
                        aircraft_type="MOTORPLANE", last_update=1_763_200_000 + self.tick)

    def connect(self):
        """A first reply: the link is connected on its first socket."""
        first = self.client.send_position(self.fix())
        self.assertTrue(first.accepted)
        self.assertEqual(LinkState.CONNECTED, first.link.state)
        self.assertEqual(1, self.link.opens)

    def quiet_sends(self, count):
        """``count`` sends 2 s apart on a link that stopped answering. The silence since the last reply is 2 s
        at the first one and 4 s at the second (degraded), 6 s at the third (lost, the socket is rebound)."""
        results = []
        for _ in range(count):
            self.clock.advance(2.0)
            results.append(self.client.send_position(self.fix()))
        return results

    def test_link_s1_quiet_link(self):
        self.connect()
        self.link.set("silent")
        self.clock.advance(2.0)
        r1 = self.client.send_position(self.fix())
        self.assertIsNone(r1.accepted)
        self.assertEqual(LinkState.DEGRADED, r1.link.state)
        self.assertEqual(1, r1.link.unanswered_sends)
        self.assertEqual(1, self.link.opens, "2 s of silence: the first unanswered send does not rebind")
        self.clock.advance(2.0)
        r2 = self.client.send_position(self.fix())
        self.assertEqual(LinkState.DEGRADED, r2.link.state)
        self.assertEqual(1, self.link.opens, "4 s of silence: the second unanswered send does not rebind")
        self.clock.advance(2.0)
        r3 = self.client.send_position(self.fix())
        self.assertEqual(LinkState.LOST, r3.link.state)
        self.assertEqual(3, r3.link.unanswered_sends)
        self.assertEqual(1, r3.link.rebinds)
        self.assertEqual(2, self.link.opens, "6 s of silence: the third unanswered send rebinds, a new transport, the host resolved again")
        self.assertEqual(2, len({t.port for t in self.link.transports}), "the local port is new")
        self.assertEqual(1, self.link.transports[0].closes, "the old socket is closed once")

    def test_link_s2_backoff(self):
        self.connect()
        self.link.set("silent")
        self.quiet_sends(3)
        self.assertEqual(2, self.link.opens)
        # The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter
        # (0.5 s here). Sends in between go on through the current socket.
        for expected, interval in ((3, 5.0), (4, 10.0), (5, 20.0), (6, 30.0), (7, 30.0)):
            before = len(self.link.sent)
            self.clock.advance(interval + 0.4)
            self.client.send_position(self.fix())
            self.assertEqual(expected - 1, self.link.opens, f"no rebind {interval + 0.4} s after the previous one")
            self.assertEqual(before + 1, len(self.link.sent), "the send went on through the current socket")
            self.clock.advance(0.1)
            self.client.send_position(self.fix())
            self.assertEqual(expected, self.link.opens, f"a rebind {interval + 0.5} s after the previous one")

    def test_link_s3_reply_resets(self):
        self.connect()
        self.link.set("silent")
        self.quiet_sends(3)
        self.clock.advance(5.5)
        self.client.send_position(self.fix())
        self.assertEqual(3, self.link.opens)
        self.link.set("reply")
        back = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, back.link.state)
        self.assertEqual(0, back.link.unanswered_sends)
        self.assertEqual(0, back.link.rebinds)
        self.assertEqual(0.0, back.link.seconds_since_last_reply)
        # The next outage starts again at the first interval.
        self.link.set("silent")
        self.quiet_sends(3)
        self.assertEqual(4, self.link.opens)
        self.clock.advance(5.4)
        self.client.send_position(self.fix())
        self.assertEqual(4, self.link.opens)
        self.clock.advance(0.1)
        self.client.send_position(self.fix())
        self.assertEqual(5, self.link.opens)

    def test_link_s4_refusal_is_life(self):
        self.connect()
        self.link.set("silent", "silent", ("refuse", Refusal(422, "units", "altitude", "m")))
        self.client.send_position(self.fix())
        self.client.send_position(self.fix())
        with self.assertRaises(RefusedError) as ctx:
            self.client.send_position(self.fix())
        self.assertEqual("units", ctx.exception.reason)
        status = self.client.link_status
        self.assertEqual(LinkState.CONNECTED, status.state)
        self.assertEqual(0, status.unanswered_sends)
        self.assertEqual(1, self.link.opens, "a refusal is a reply: no rebind")

    def test_link_s5_platform_signal(self):
        self.connect()
        # Within the startup grace the signal changes nothing.
        self.clock.advance(2.9)
        self.client.notify_network_changed()
        self.client.send_position(self.fix())
        self.assertEqual(1, self.link.opens)
        # After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
        self.clock.advance(0.1)
        self.link.set("silent")
        self.quiet_sends(3)
        self.assertEqual(2, self.link.opens)
        self.clock.advance(1.0)
        self.client.notify_network_changed()
        self.client.send_position(self.fix())
        self.assertEqual(3, self.link.opens, "the next send rebinds first")
        self.clock.advance(5.4)
        self.client.send_position(self.fix())
        self.assertEqual(3, self.link.opens)
        self.clock.advance(0.1)
        self.client.send_position(self.fix())
        self.assertEqual(4, self.link.opens)

    def test_link_s15_repeated_platform_signal(self):
        self.connect()
        # The first report of a network is recorded, even during the grace.
        self.client.notify_network_changed("100:cellular")
        self.clock.advance(3.1)
        self.link.set("silent")
        self.quiet_sends(3)
        self.assertEqual(2, self.link.opens)
        # The same network reported again, after the grace, changes nothing: the backoff holds.
        self.clock.advance(1.0)
        self.client.notify_network_changed("100:cellular")
        self.client.send_position(self.fix())
        self.assertEqual(2, self.link.opens, "a repeated signal for the same network does not rebind")
        # Another network does.
        self.client.notify_network_changed("101:wifi")
        self.client.send_position(self.fix())
        self.assertEqual(3, self.link.opens, "a new network rebinds at the next send")
        # Without an identity, every signal counts, as before.
        self.clock.advance(1.0)
        self.client.notify_network_changed()
        self.client.send_position(self.fix())
        self.assertEqual(4, self.link.opens)

    def test_link_s6_rebind_fails(self):
        self.connect()
        self.link.set("silent")
        self.link.open_fails = True
        self.quiet_sends(3)
        self.assertEqual(1, self.link.transports[0].closes, "the old socket is closed exactly once")
        self.assertEqual(2, self.link.opens)
        # The client stays usable: the send returns unanswered, and a rebind follows the backoff.
        self.link.open_fails = False
        self.link.open_hangs = 0.2
        self.clock.advance(5.5)
        held = self.client.send_position(self.fix())
        self.assertIsNone(held.accepted)
        self.assertEqual(LinkState.LOST, held.link.state)
        self.assertEqual(2, held.link.rebinds)
        self.link.open_hangs = 0.0
        self.link.set("reply")
        self.clock.advance(10.5)
        back = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, back.link.state)
        time.sleep(0.25)
        self.assertEqual(1, self.link.transports[2].closes, "a transport that opened after the limit is closed, not leaked")

    def test_link_s7_dead_socket(self):
        self.connect()
        self.link.set("dead", "reply")
        dead = self.client.send_position(self.fix())
        self.assertIsNone(dead.accepted)
        self.assertEqual(LinkState.DEGRADED, dead.link.state)
        self.assertEqual(0, dead.link.rebinds, "a dead socket is replaced outside the backoff")
        self.assertEqual(2, self.link.opens, "the socket is replaced at once")
        self.assertEqual(1, self.link.transports[0].closes)
        back = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, back.link.state)
        self.assertEqual(3, len(self.link.sent), "connect, the dead send, the next one: the dead send was not retried")

    def test_link_s8_offline_errors_are_quiet(self):
        self.connect()
        self.link.set("offline")
        self.quiet_sends(5)
        status = self.client.link_status
        self.assertEqual(LinkState.LOST, status.state)
        self.assertEqual(5, status.unanswered_sends)
        self.assertEqual(1, len(self.warnings), "one warning in 30 s whatever the number of sends")
        self.clock.advance(30.0)
        self.client.send_position(self.fix())
        self.assertEqual(2, len(self.warnings))

    def test_link_s9_other_errors_surface(self):
        self.connect()
        self.link.set("other")
        with self.assertRaises(TransportError) as ctx:
            self.client.send_position(self.fix())
        self.assertIn("Permission denied", str(ctx.exception))
        status = self.client.link_status
        self.assertEqual(LinkState.CONNECTED, status.state)
        self.assertEqual(0, status.unanswered_sends)

    def test_link_s11_replace_never_queue(self):
        self.connect()
        self.link.set(("hold", 0.3), "reply")
        a, b, c = self.fix(), self.fix(), self.fix()
        results = [None, None, None]

        def send(i, p):
            results[i] = self.client.send_position(p)

        threads = [threading.Thread(target=send, args=(0, a))]
        threads[0].start()
        time.sleep(0.05)
        threads.append(threading.Thread(target=send, args=(1, b)))
        threads[1].start()
        time.sleep(0.05)
        threads.append(threading.Thread(target=send, args=(2, c)))
        threads[2].start()
        for t in threads:
            t.join()
        self.assertIsNone(results[0].accepted, "the held send returned unanswered")
        self.assertTrue(results[1].skipped, "the older waiting position was replaced")
        self.assertTrue(results[2].accepted, "the newest position went")
        self.assertEqual(3, len(self.link.sent), "connect, the held send, the newest: never the replaced one")

    def test_link_s12_state_is_exposed(self):
        self.connect()
        self.link.set("silent")
        self.quiet_sends(3)
        self.link.set("reply")
        back = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, back.link.state)
        self.assertEqual([LinkState.CONNECTED, LinkState.DEGRADED, LinkState.LOST, LinkState.CONNECTED], self.states)

    def test_link_s13_clock_jumps_are_ignored(self):
        self.connect()
        self.clock.advance(3600.0)
        later = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, later.link.state)
        self.assertEqual(1, self.link.opens, "time alone never rebinds: only unanswered sends do")
        # The fake clock is the monotonic clock: an hour of it without a reply is an hour of silence, so the next
        # unanswered send is lost and rebinds. A wall clock change is never seen by the supervisor.
        self.link.set("silent")
        self.clock.advance(3600.0)
        quiet = self.client.send_position(self.fix())
        self.assertEqual(LinkState.LOST, quiet.link.state)
        self.assertEqual(1, quiet.link.rebinds)
        self.assertEqual(2, self.link.opens)

    def test_link_s14_key_revoked(self):
        self.connect()
        self.link.set(("refuse", Refusal(403, "key_revoked", None, "This key is revoked.")))
        for _ in range(2):
            with self.assertRaises(RefusedError) as ctx:
                self.client.send_position(self.fix())
            self.assertEqual(("key_revoked", 403), (ctx.exception.reason, ctx.exception.status))
        status = self.client.link_status
        self.assertEqual(LinkState.KEY_REVOKED, status.state)
        self.assertEqual(1, self.link.opens, "the link works, the key does not: no rebind")
        self.assertEqual([LinkState.CONNECTED, LinkState.KEY_REVOKED], self.states)
        self.link.set("reply")
        back = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTED, back.link.state)

    def test_before_the_first_reply_the_state_stays_connecting_then_lost(self):
        self.link.set("silent")
        r1 = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTING, r1.link.state)
        # Before any reply the silence counts from the first send, which is itself unanswered at silence 0.
        self.clock.advance(2.5)
        r2 = self.client.send_position(self.fix())
        self.assertEqual(LinkState.CONNECTING, r2.link.state, "2.5 s of silence: still connecting, never degraded")
        self.clock.advance(2.5)
        r3 = self.client.send_position(self.fix())
        self.assertEqual(LinkState.LOST, r3.link.state, "5 s of silence since the first send")
        self.assertEqual([LinkState.LOST], self.states)

    def test_five_seconds_of_silence_make_one_unanswered_send_lost(self):
        """A sender every 5 s is lost at its first unanswered send, never degraded: the silence decides, not
        the number of sends."""
        self.connect()
        self.link.set("silent")
        self.clock.advance(5.0)
        lost = self.client.send_position(self.fix())
        self.assertEqual(LinkState.LOST, lost.link.state)
        self.assertEqual(1, lost.link.unanswered_sends)
        self.assertEqual(1, lost.link.rebinds)
        self.assertEqual(2, self.link.opens, "rebound inside that first unanswered send")
        self.assertEqual([LinkState.CONNECTED, LinkState.LOST], self.states, "never degraded")

    def test_the_platform_errors_are_classified(self):
        kind = lambda e: UdpTransportFailure.classify(e).kind  # noqa: E731
        self.assertEqual("offline", kind(OSError(errno.ENETUNREACH, "Network is unreachable")))
        self.assertEqual("offline", kind(OSError(errno.EPERM, "Operation not permitted")))
        self.assertEqual("offline", kind(socket.gaierror(8, "nodename nor servname provided")))
        self.assertEqual("offline", kind(socket.timeout("timed out")))
        self.assertEqual("dead_socket", kind(OSError(errno.EBADF, "Bad file descriptor")))
        self.assertEqual("dead_socket", kind(OSError(errno.ENOTCONN, "Socket is not connected")))
        self.assertEqual("other", kind(OSError(errno.EACCES, "Permission denied")))
        self.assertEqual("other", kind(OSError(errno.EADDRINUSE, "Address already in use")))


if __name__ == "__main__":
    unittest.main()
