package app.safesky.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.BindException;
import java.net.PortUnreachableException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The shared link scenarios of sdk/README.md (S1 to S15), against a fake transport and a fake clock: no test
 * sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send on
 * the JVM never blocks.
 */
class LinkTest {

    static final String KEY = "ssn_test_unittest0000000000000000000000000000000000";
    static final TrafficItem OTHER = new TrafficItem("SN0123456789", 50.7, 4.4, 600, 1763200000L, 30.0, 90.0,
            "GLIDER", Status.AIRBORNE, null, null, null, 1500L);

    /** What the fake transport does with the next send: a word, or a word with a value. */
    static final class Behaviour {
        final String kind;
        final Object value;

        Behaviour(String kind, Object value) {
            this.kind = kind;
            this.value = value;
        }

        static Behaviour of(String kind) {
            return new Behaviour(kind, null);
        }
    }

    /** The fake link: makes the transports, scripts them, counts the opens and gives a new local port each time. */
    static final class FakeLink {
        final Deque<Behaviour> script = new ArrayDeque<>(Collections.singletonList(Behaviour.of("reply")));
        final List<FakeTransport> transports = Collections.synchronizedList(new ArrayList<>());
        final List<byte[]> sent = Collections.synchronizedList(new ArrayList<>());
        volatile boolean openFails;
        volatile long openHangsMillis;

        int opens() {
            return transports.size();
        }

        synchronized void set(Behaviour... behaviours) {
            script.clear();
            script.addAll(Arrays.asList(behaviours));
        }

        /** The next behaviour; the last one repeats. */
        synchronized Behaviour next() {
            return script.size() > 1 ? script.removeFirst() : script.peekFirst();
        }

        FakeTransport make(String host, int port) {
            FakeTransport t = new FakeTransport(this, 40000 + transports.size() + 1);
            transports.add(t);
            return t;
        }
    }

    static final class FakeTransport implements UdpTransport {
        final FakeLink link;
        final int port;
        final Deque<byte[]> mailbox = new ArrayDeque<>();
        volatile int closes;

        FakeTransport(FakeLink link, int port) {
            this.link = link;
            this.port = port;
        }

        @Override
        public void open() throws IOException {
            if (link.openFails) {
                throw new SocketException("Network is unreachable");
            }
            if (link.openHangsMillis > 0) {
                try {
                    Thread.sleep(link.openHangsMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        @Override
        public void send(byte[] datagram) throws IOException {
            link.sent.add(datagram);
            Behaviour b = link.next();
            switch (b.kind) {
                case "reply":
                    synchronized (mailbox) {
                        mailbox.add(Codec.encodeBinaryReply(1, 1, Collections.singletonList(OTHER)));
                    }
                    break;
                case "silent":
                    break;
                case "refuse":
                    synchronized (mailbox) {
                        mailbox.add(Codec.encodeBinaryRefusal((Refusal) b.value));
                    }
                    break;
                case "offline":
                    throw new SocketException("sendto failed: ENETUNREACH (Network is unreachable)");
                case "dead":
                    throw new SocketException("Socket is closed");
                case "other":
                    throw new SocketException("Permission denied");
                case "hold":
                    try {
                        Thread.sleep((Long) b.value);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new SocketException("Network is unreachable");
                default:
                    throw new IllegalStateException(b.kind);
            }
        }

        @Override
        public byte[] receive(int timeoutMillis) {
            synchronized (mailbox) {
                return mailbox.pollFirst();
            }
        }

        @Override
        public void drain() {
            synchronized (mailbox) {
                mailbox.clear();
            }
        }

        @Override
        public void close() {
            closes++;
        }
    }

    static final class FakeClock {
        volatile long now = 1_000_000_000_000L;

        void advance(double seconds) {
            now += (long) (seconds * 1e9);
        }
    }

    private FakeLink link;
    private FakeClock clock;
    private final List<LinkState> states = Collections.synchronizedList(new ArrayList<>());
    private final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
    private SafeSkyNetworkClient client;
    private long tick;

    @BeforeEach
    void setUp() {
        link = new FakeLink();
        clock = new FakeClock();
        states.clear();
        warnings.clear();
        tick = 0;
        client = SafeSkyNetworkClient.builder(KEY).udpAddress("udp.test", 52100).minInterval(Duration.ZERO)
                .linkSupervision(LinkSupervisionOptions.defaults().withRebindTimeout(Duration.ofMillis(50)))
                .build();
        client.useTestHooks(() -> clock.now, link::make, upTo -> 0.5);
        client.setLinkObserver(new LinkObserver() {
            @Override
            public void stateChanged(LinkState state) {
                states.add(state);
            }

            @Override
            public void warning(String message) {
                warnings.add(message);
            }
        });
    }

    @AfterEach
    void tearDown() {
        client.close();
    }

    /** A position of the same aircraft with a fix one second newer than the previous one. */
    private Position fix() {
        tick += 1;
        return Position.builder().id("link-1").latitude(50.6943).longitude(4.3907).altitude(450).groundSpeed(42)
                .course(270).aircraftType(AircraftType.MOTORPLANE).lastUpdate(1_763_200_000L + tick).build();
    }

    private void sendMany(int n) {
        for (int i = 0; i < n; i++) {
            client.sendPosition(fix());
        }
    }

    /**
     * Unanswered sends 2 s apart, as the shared scenarios script them: the silence since the last reply grows 2, 4,
     * 6 s, so the first two are degraded and the third loses the link.
     */
    private void sendQuietly(int n) {
        for (int i = 0; i < n; i++) {
            clock.advance(2.0);
            client.sendPosition(fix());
        }
    }

    /** A first reply: the link is connected on its first socket. */
    private void connect() {
        SendResult first = client.sendPosition(fix());
        assertEquals(Boolean.TRUE, first.accepted());
        assertEquals(LinkState.CONNECTED, first.link().state());
        assertEquals(1, link.opens());
    }

    @Test
    void link_s1_quiet_link() {
        connect();
        link.set(Behaviour.of("silent"));
        clock.advance(2.0);
        SendResult r1 = client.sendPosition(fix());
        assertNull(r1.accepted());
        assertEquals(LinkState.DEGRADED, r1.link().state());
        assertEquals(1, r1.link().unansweredSends());
        assertEquals(1, link.opens(), "the first unanswered send, at 2 s of silence, does not rebind");
        clock.advance(2.0);
        SendResult r2 = client.sendPosition(fix());
        assertEquals(LinkState.DEGRADED, r2.link().state());
        assertEquals(1, link.opens(), "the second unanswered send, at 4 s of silence, does not rebind");
        clock.advance(2.0);
        SendResult r3 = client.sendPosition(fix());
        assertEquals(LinkState.LOST, r3.link().state());
        assertEquals(3, r3.link().unansweredSends());
        assertEquals(1, r3.link().rebinds());
        assertEquals(2, link.opens(),
                "the third unanswered send, at 6 s of silence, rebinds: a new transport, the host resolved again");
        Set<Integer> ports = new HashSet<>();
        for (FakeTransport t : link.transports) {
            ports.add(t.port);
        }
        assertEquals(2, ports.size(), "the local port is new");
        assertEquals(1, link.transports.get(0).closes, "the old socket is closed once");
    }

    @Test
    void link_s2_backoff() {
        connect();
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        assertEquals(2, link.opens());
        // The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
        // here). Sends in between go on through the current socket.
        int[] expected = {3, 4, 5, 6, 7};
        double[] intervals = {5, 10, 20, 30, 30};
        for (int i = 0; i < expected.length; i++) {
            int before = link.sent.size();
            clock.advance(intervals[i] + 0.4);
            client.sendPosition(fix());
            assertEquals(expected[i] - 1, link.opens(), "no rebind " + (intervals[i] + 0.4) + " s after the previous");
            assertEquals(before + 1, link.sent.size(), "the send went on through the current socket");
            clock.advance(0.1);
            client.sendPosition(fix());
            assertEquals(expected[i], link.opens(), "a rebind " + (intervals[i] + 0.5) + " s after the previous one");
        }
    }

    @Test
    void link_s3_reply_resets() {
        connect();
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        clock.advance(5.5);
        client.sendPosition(fix());
        assertEquals(3, link.opens());
        link.set(Behaviour.of("reply"));
        SendResult back = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, back.link().state());
        assertEquals(0, back.link().unansweredSends());
        assertEquals(0, back.link().rebinds());
        assertEquals(Duration.ZERO, back.link().sinceLastReply());
        // The next outage starts again at 5 s of silence and at the first interval.
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        assertEquals(4, link.opens());
        clock.advance(5.4);
        client.sendPosition(fix());
        assertEquals(4, link.opens());
        clock.advance(0.1);
        client.sendPosition(fix());
        assertEquals(5, link.opens());
    }

    @Test
    void link_s4_refusal_is_life() {
        connect();
        link.set(Behaviour.of("silent"), Behaviour.of("silent"),
                new Behaviour("refuse", new Refusal(422, "units", "altitude", "m")));
        sendMany(2);
        RefusedException e = assertThrows(RefusedException.class, () -> client.sendPosition(fix()));
        assertEquals("units", e.reason());
        LinkStatus status = client.linkStatus();
        assertEquals(LinkState.CONNECTED, status.state());
        assertEquals(0, status.unansweredSends());
        assertEquals(1, link.opens(), "a refusal is a reply: no rebind");
    }

    @Test
    void link_s5_platform_signal() {
        connect();
        // Within the startup grace the signal changes nothing.
        clock.advance(2.9);
        client.notifyNetworkChanged();
        client.sendPosition(fix());
        assertEquals(1, link.opens());
        // After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
        clock.advance(0.1);
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        assertEquals(2, link.opens());
        clock.advance(1.0);
        client.notifyNetworkChanged();
        client.sendPosition(fix());
        assertEquals(3, link.opens(), "the next send rebinds first");
        clock.advance(5.4);
        client.sendPosition(fix());
        assertEquals(3, link.opens());
        clock.advance(0.1);
        client.sendPosition(fix());
        assertEquals(4, link.opens());
    }

    @Test
    void link_s6_rebind_fails() throws InterruptedException {
        connect();
        link.set(Behaviour.of("silent"));
        link.openFails = true;
        sendQuietly(3);
        assertEquals(1, link.transports.get(0).closes, "the old socket is closed exactly once");
        assertEquals(2, link.opens());
        // The client stays usable: the send returns unanswered, and a rebind follows the backoff.
        link.openFails = false;
        link.openHangsMillis = 200;
        clock.advance(5.5);
        SendResult held = client.sendPosition(fix());
        assertNull(held.accepted());
        assertEquals(LinkState.LOST, held.link().state());
        assertEquals(2, held.link().rebinds());
        link.openHangsMillis = 0;
        link.set(Behaviour.of("reply"));
        clock.advance(10.5);
        SendResult back = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, back.link().state());
        Thread.sleep(250);
        assertEquals(1, link.transports.get(2).closes, "a transport that opened after the limit is closed, not leaked");
    }

    @Test
    void link_s7_dead_socket() {
        connect();
        link.set(Behaviour.of("dead"), Behaviour.of("reply"));
        SendResult dead = client.sendPosition(fix());
        assertNull(dead.accepted());
        assertEquals(LinkState.DEGRADED, dead.link().state());
        assertEquals(0, dead.link().rebinds(), "a dead socket is replaced outside the backoff");
        assertEquals(2, link.opens(), "the socket is replaced at once");
        assertEquals(1, link.transports.get(0).closes);
        SendResult back = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, back.link().state());
        assertEquals(3, link.sent.size(), "connect, the dead send, the next one: the dead send was not retried");
    }

    @Test
    void link_s8_offline_errors_are_quiet() {
        connect();
        link.set(Behaviour.of("offline"));
        sendQuietly(5);
        LinkStatus status = client.linkStatus();
        assertEquals(LinkState.LOST, status.state());
        assertEquals(5, status.unansweredSends());
        assertEquals(1, warnings.size(), "one warning in 30 s whatever the number of sends");
        clock.advance(30.0);
        client.sendPosition(fix());
        assertEquals(2, warnings.size());
    }

    @Test
    void link_s9_other_errors_surface() {
        connect();
        link.set(Behaviour.of("other"));
        TransportException e = assertThrows(TransportException.class, () -> client.sendPosition(fix()));
        assertTrue(e.getMessage().contains("Permission denied"), e.getMessage());
        LinkStatus status = client.linkStatus();
        assertEquals(LinkState.CONNECTED, status.state());
        assertEquals(0, status.unansweredSends());
    }

    @Test
    void link_s11_replace_never_queue() throws InterruptedException {
        connect();
        link.set(new Behaviour("hold", 300L), Behaviour.of("reply"));
        Position a = fix();
        Position b = fix();
        Position c = fix();
        SendResult[] results = new SendResult[3];
        Thread ta = new Thread(() -> results[0] = client.sendPosition(a));
        ta.start();
        Thread.sleep(50);
        Thread tb = new Thread(() -> results[1] = client.sendPosition(b));
        tb.start();
        Thread.sleep(50);
        Thread tc = new Thread(() -> results[2] = client.sendPosition(c));
        tc.start();
        ta.join();
        tb.join();
        tc.join();
        assertNull(results[0].accepted(), "the held send returned unanswered");
        assertTrue(results[1].skipped(), "the older waiting position was replaced");
        assertEquals(Boolean.TRUE, results[2].accepted(), "the newest position went");
        assertEquals(3, link.sent.size(), "connect, the held send, the newest: never the replaced one");
    }

    @Test
    void link_s12_state_is_exposed() {
        connect();
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        link.set(Behaviour.of("reply"));
        SendResult back = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, back.link().state());
        assertEquals(Arrays.asList(LinkState.CONNECTED, LinkState.DEGRADED, LinkState.LOST, LinkState.CONNECTED),
                new ArrayList<>(states));
    }

    @Test
    void link_s13_clock_jumps_are_ignored() {
        connect();
        clock.advance(3600.0);
        SendResult later = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, later.link().state());
        assertEquals(1, link.opens(), "time alone never rebinds: only unanswered sends do");
        // The fake clock is the monotonic clock: an hour on it is an hour of real silence, noticed at the next
        // unanswered send, which loses the link.
        link.set(Behaviour.of("silent"));
        client.sendPosition(fix());
        clock.advance(3600.0);
        SendResult quiet = client.sendPosition(fix());
        assertEquals(LinkState.LOST, quiet.link().state());
        assertEquals(1, quiet.link().rebinds());
        assertEquals(2, link.opens());
    }

    @Test
    void link_s14_key_revoked() {
        connect();
        link.set(new Behaviour("refuse", new Refusal(403, "key_revoked", null, "This key is revoked.")));
        for (int i = 0; i < 2; i++) {
            RefusedException e = assertThrows(RefusedException.class, () -> client.sendPosition(fix()));
            assertEquals("key_revoked", e.reason());
            assertEquals(403, e.status());
        }
        LinkStatus status = client.linkStatus();
        assertEquals(LinkState.KEY_REVOKED, status.state());
        assertEquals(1, link.opens(), "the link works, the key does not: no rebind");
        assertEquals(Arrays.asList(LinkState.CONNECTED, LinkState.KEY_REVOKED), new ArrayList<>(states));
        link.set(Behaviour.of("reply"));
        SendResult back = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTED, back.link().state());
    }

    @Test
    void link_s15_repeated_platform_signal() {
        connect();
        // The first report of a network is recorded, even during the grace.
        client.notifyNetworkChanged("100:cellular");
        clock.advance(3.1);
        link.set(Behaviour.of("silent"));
        sendQuietly(3);
        assertEquals(2, link.opens());
        // The same network reported again, after the grace, changes nothing: the backoff holds.
        clock.advance(1.0);
        client.notifyNetworkChanged("100:cellular");
        client.sendPosition(fix());
        assertEquals(2, link.opens(), "a repeated signal for the same network does not rebind");
        // Another network does.
        client.notifyNetworkChanged("101:wifi");
        client.sendPosition(fix());
        assertEquals(3, link.opens(), "a new network rebinds at the next send");
        // Without an identity, every signal counts, as before.
        clock.advance(1.0);
        client.notifyNetworkChanged();
        client.sendPosition(fix());
        assertEquals(4, link.opens());
    }

    @Test
    void beforeTheFirstReplyTheStateStaysConnectingThenLost() {
        // Before any reply the silence counts from the first send (itself at 0 s): 2.5 s apart, the third send is
        // at 5 s of silence.
        link.set(Behaviour.of("silent"));
        SendResult r1 = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTING, r1.link().state());
        clock.advance(2.5);
        SendResult r2 = client.sendPosition(fix());
        assertEquals(LinkState.CONNECTING, r2.link().state());
        clock.advance(2.5);
        SendResult r3 = client.sendPosition(fix());
        assertEquals(LinkState.LOST, r3.link().state());
        assertEquals(Collections.singletonList(LinkState.LOST), new ArrayList<>(states));
    }

    @Test
    void fiveSecondsOfSilenceLoseTheLinkAtOneUnansweredSend() {
        connect();
        clock.advance(5.0);
        link.set(Behaviour.of("silent"));
        SendResult r = client.sendPosition(fix());
        assertEquals(LinkState.LOST, r.link().state(), "lost directly, never degraded");
        assertEquals(1, r.link().unansweredSends());
        assertEquals(1, r.link().rebinds());
        assertEquals(2, link.opens());
        assertEquals(Arrays.asList(LinkState.CONNECTED, LinkState.LOST), new ArrayList<>(states));
    }

    @Test
    void thePlatformErrorsAreClassified() {
        assertEquals(UdpTransportFailure.Kind.OFFLINE,
                UdpTransportFailure.classify(new SocketException("sendto failed: ENETUNREACH (Network is unreachable)")).kind);
        assertEquals(UdpTransportFailure.Kind.OFFLINE,
                UdpTransportFailure.classify(new SocketException("Network is unreachable")).kind);
        assertEquals(UdpTransportFailure.Kind.OFFLINE,
                UdpTransportFailure.classify(new SocketException("sendto failed: EPERM (Operation not permitted)")).kind);
        assertEquals(UdpTransportFailure.Kind.OFFLINE,
                UdpTransportFailure.classify(new UnknownHostException("udp.safesky-network.com")).kind);
        assertEquals(UdpTransportFailure.Kind.OFFLINE,
                UdpTransportFailure.classify(new PortUnreachableException("ICMP Port Unreachable")).kind);
        assertEquals(UdpTransportFailure.Kind.DEAD_SOCKET,
                UdpTransportFailure.classify(new SocketException("Socket is closed")).kind);
        assertEquals(UdpTransportFailure.Kind.DEAD_SOCKET,
                UdpTransportFailure.classify(new SocketException("sendto failed: EBADF (Bad file descriptor)")).kind);
        assertEquals(UdpTransportFailure.Kind.OTHER,
                UdpTransportFailure.classify(new SocketException("Permission denied")).kind);
        assertEquals(UdpTransportFailure.Kind.OTHER,
                UdpTransportFailure.classify(new BindException("Address already in use")).kind);
    }
}
