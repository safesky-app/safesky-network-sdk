package app.safesky.network

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.BindException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.ArrayDeque
import java.util.Collections
import kotlin.concurrent.thread

// The shared link scenarios of sdk/README.md (S1 to S14), against a fake transport and a fake clock: no test
// sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send on
// the JVM never blocks.

private const val KEY = "ssn_test_unittest0000000000000000000000000000000000"

private val OTHER = TrafficItem(id = "SN0123456789", latitude = 50.7, longitude = 4.4, altitude = 600,
    lastUpdate = 1763200000, groundSpeed = 30.0, course = 90.0, aircraftType = "GLIDER", status = AIRBORNE,
    distance = 1500)

/** What the fake transport does with the next send. */
private sealed class Behaviour {
    object Reply : Behaviour()
    object Silent : Behaviour()
    class Refuse(val refusal: Refusal) : Behaviour()
    object Offline : Behaviour()
    object DeadSocket : Behaviour()
    object Other : Behaviour()
    class Hold(val millis: Long) : Behaviour()
}

/** The fake link: makes the transports, scripts them, counts the opens and gives a new local port each time. */
private class FakeLink {
    private val lock = Any()
    private var script: MutableList<Behaviour> = mutableListOf(Behaviour.Reply)
    val transports: MutableList<FakeTransport> = Collections.synchronizedList(ArrayList())
    val sent: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    @Volatile var openFails = false
    @Volatile var openHangsMillis = 0L

    val opens: Int get() = transports.size

    fun set(vararg behaviours: Behaviour) {
        synchronized(lock) { script = behaviours.toMutableList() }
    }

    /** The next behaviour; the last one repeats. */
    fun next(): Behaviour = synchronized(lock) { if (script.size > 1) script.removeAt(0) else script[0] }

    fun make(): FakeTransport = FakeTransport(this, 40000 + transports.size + 1).also { transports.add(it) }
}

private class FakeTransport(val link: FakeLink, val port: Int) : UdpTransport {
    private val mailbox = ArrayDeque<ByteArray>()
    @Volatile var closes = 0

    override fun open() {
        if (link.openFails) throw SocketException("Network is unreachable")
        if (link.openHangsMillis > 0) Thread.sleep(link.openHangsMillis)
    }

    override fun send(datagram: ByteArray) {
        link.sent.add(datagram)
        when (val behaviour = link.next()) {
            Behaviour.Reply -> synchronized(mailbox) { mailbox.add(Codec.encodeBinaryReply(1, 1, listOf(OTHER))) }
            Behaviour.Silent -> {}
            is Behaviour.Refuse -> synchronized(mailbox) { mailbox.add(Codec.encodeBinaryRefusal(behaviour.refusal)) }
            Behaviour.Offline -> throw SocketException("sendto failed: ENETUNREACH (Network is unreachable)")
            Behaviour.DeadSocket -> throw SocketException("Socket is closed")
            Behaviour.Other -> throw SocketException("Permission denied")
            is Behaviour.Hold -> {
                Thread.sleep(behaviour.millis)
                throw SocketException("Network is unreachable")
            }
        }
    }

    override fun receive(timeoutMillis: Int): ByteArray? = synchronized(mailbox) { mailbox.pollFirst() }

    override fun drain() = synchronized(mailbox) { mailbox.clear() }

    override fun close() {
        closes++
    }
}

/** A monotonic clock the tests move by hand. */
private class FakeClock {
    @Volatile var now = 1_000_000_000_000L

    fun advance(seconds: Double) {
        now += (seconds * 1e9).toLong()
    }
}

private class Recorder {
    val states: MutableList<LinkState> = Collections.synchronizedList(ArrayList())
    val warnings: MutableList<String> = Collections.synchronizedList(ArrayList())
}

class LinkTest {
    private lateinit var link: FakeLink
    private lateinit var clock: FakeClock
    private lateinit var recorder: Recorder
    private lateinit var client: Client
    private var tick = 0L

    /** A position of the same aircraft with a fix one second newer than the previous one. */
    private fun fix(id: String = "link-1"): Position {
        tick += 1
        return Position(id = id, latitude = 50.6943, longitude = 4.3907, altitude = 450.0, groundSpeed = 42.0,
            course = 270.0, aircraftType = "MOTORPLANE", lastUpdate = 1_763_200_000 + tick)
    }

    @BeforeEach
    fun setUp() {
        link = FakeLink()
        clock = FakeClock()
        recorder = Recorder()
        tick = 0
        client = Client(KEY, udpAddress = UdpAddress("udp.test", 52100), minInterval = 0.0,
            linkSupervision = LinkSupervisionOptions(rebindTimeout = 0.05))
        client.useTestHooks({ clock.now }, { link.make() }, { 0.5 })
        client.setLinkObserver(LinkObserver({ recorder.states.add(it) }, { recorder.warnings.add(it) }))
    }

    @AfterEach
    fun tearDown() = client.close()

    /** The send check (specification 4.8): what it returns reaches the observer at once, outside the rate limit. */
    @Test
    fun `the send check warns through the observer, outside the offline rate limit`() {
        var message: String? = null
        client.setSendCheck { message }
        link.set(Behaviour.Reply)
        client.sendPosition(fix())
        assertEquals(0, recorder.warnings.size)
        message = "background"
        client.sendPosition(fix())
        client.sendPosition(fix())
        assertEquals(listOf("background", "background"), recorder.warnings, "once is the check's own business")
        client.setSendCheck(null)
        client.sendPosition(fix())
        assertEquals(2, recorder.warnings.size)
    }

    /** [count] unanswered sends 2 s apart: 2 s and 4 s of silence are degraded, 6 s is lost. */
    private fun quiet(count: Int) = repeat(count) {
        clock.advance(2.0)
        client.sendPosition(fix())
    }

    /** A first reply: the link is connected on its first socket. */
    private fun connect() {
        val first = client.sendPosition(fix())
        assertEquals(true, first.accepted)
        assertEquals(LinkState.CONNECTED, first.link?.state)
        assertEquals(1, link.opens)
    }

    @Test
    fun link_s1_quiet_link() {
        connect()
        link.set(Behaviour.Silent)
        clock.advance(2.0)
        val r1 = client.sendPosition(fix())
        assertNull(r1.accepted)
        assertEquals(LinkState.DEGRADED, r1.link?.state)
        assertEquals(1, r1.link?.unansweredSends)
        assertEquals(1, link.opens, "2 s of silence: no rebind")
        clock.advance(2.0)
        val r2 = client.sendPosition(fix())
        assertEquals(LinkState.DEGRADED, r2.link?.state)
        assertEquals(1, link.opens, "4 s of silence: no rebind")
        clock.advance(2.0)
        val r3 = client.sendPosition(fix())
        assertEquals(LinkState.LOST, r3.link?.state)
        assertEquals(3, r3.link?.unansweredSends)
        assertEquals(1, r3.link?.rebinds)
        assertEquals(2, link.opens, "6 s of silence: the link is lost and rebinds, a new transport, so the host is resolved again")
        assertEquals(2, link.transports.map { it.port }.toSet().size, "the local port is new")
        assertEquals(1, link.transports[0].closes, "the old socket is closed once")
    }

    @Test
    fun link_s2_backoff() {
        connect()
        link.set(Behaviour.Silent)
        quiet(3)
        assertEquals(2, link.opens)
        // The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
        // here). Sends in between go on through the current socket.
        for ((expected, interval) in listOf(3 to 5.0, 4 to 10.0, 5 to 20.0, 6 to 30.0, 7 to 30.0)) {
            val before = link.sent.size
            clock.advance(interval + 0.4)
            client.sendPosition(fix())
            assertEquals(expected - 1, link.opens, "no rebind ${interval + 0.4} s after the previous one")
            assertEquals(before + 1, link.sent.size, "the send went on through the current socket")
            clock.advance(0.1)
            client.sendPosition(fix())
            assertEquals(expected, link.opens, "a rebind ${interval + 0.5} s after the previous one")
        }
    }

    @Test
    fun link_s3_reply_resets() {
        connect()
        link.set(Behaviour.Silent)
        quiet(3)
        clock.advance(5.5)
        client.sendPosition(fix())
        assertEquals(3, link.opens)
        link.set(Behaviour.Reply)
        val back = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, back.link?.state)
        assertEquals(0, back.link?.unansweredSends)
        assertEquals(0, back.link?.rebinds)
        assertEquals(0.0, back.link?.secondsSinceLastReply)
        // The next outage starts again at the first interval.
        link.set(Behaviour.Silent)
        quiet(3)
        assertEquals(4, link.opens)
        clock.advance(5.4)
        client.sendPosition(fix())
        assertEquals(4, link.opens)
        clock.advance(0.1)
        client.sendPosition(fix())
        assertEquals(5, link.opens)
    }

    @Test
    fun link_s4_refusal_is_life() {
        connect()
        link.set(Behaviour.Silent, Behaviour.Silent, Behaviour.Refuse(Refusal(422, "units", "altitude", "m")))
        client.sendPosition(fix())
        client.sendPosition(fix())
        val e = assertThrows(RefusedException::class.java) { client.sendPosition(fix()) }
        assertEquals("units", e.reason)
        val status = client.linkStatus
        assertEquals(LinkState.CONNECTED, status.state)
        assertEquals(0, status.unansweredSends)
        assertEquals(1, link.opens, "a refusal is a reply: no rebind")
    }

    @Test
    fun link_s5_platform_signal() {
        connect()
        // Within the startup grace the signal changes nothing.
        clock.advance(2.9)
        client.notifyNetworkChanged()
        client.sendPosition(fix())
        assertEquals(1, link.opens)
        // After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
        clock.advance(0.1)
        link.set(Behaviour.Silent)
        quiet(3)
        assertEquals(2, link.opens)
        clock.advance(1.0)
        client.notifyNetworkChanged()
        client.sendPosition(fix())
        assertEquals(3, link.opens, "the next send rebinds first")
        clock.advance(5.4)
        client.sendPosition(fix())
        assertEquals(3, link.opens)
        clock.advance(0.1)
        client.sendPosition(fix())
        assertEquals(4, link.opens)
    }

    @Test
    fun link_s6_rebind_fails() {
        connect()
        link.set(Behaviour.Silent)
        link.openFails = true
        quiet(3)
        assertEquals(1, link.transports[0].closes, "the old socket is closed exactly once")
        assertEquals(2, link.opens)
        // The client stays usable: the send returns unanswered, and a rebind follows the backoff.
        link.openFails = false
        link.openHangsMillis = 200
        clock.advance(5.5)
        val held = client.sendPosition(fix())
        assertNull(held.accepted)
        assertEquals(LinkState.LOST, held.link?.state)
        assertEquals(2, held.link?.rebinds)
        link.openHangsMillis = 0
        link.set(Behaviour.Reply)
        clock.advance(10.5)
        val back = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, back.link?.state)
        Thread.sleep(250)
        assertEquals(1, link.transports[2].closes, "a transport that opened after the limit is closed, not leaked")
    }

    @Test
    fun link_s7_dead_socket() {
        connect()
        link.set(Behaviour.DeadSocket, Behaviour.Reply)
        val dead = client.sendPosition(fix())
        assertNull(dead.accepted)
        assertEquals(LinkState.DEGRADED, dead.link?.state)
        assertEquals(0, dead.link?.rebinds, "a dead socket is replaced outside the backoff")
        assertEquals(2, link.opens, "the socket is replaced at once")
        assertEquals(1, link.transports[0].closes)
        val back = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, back.link?.state)
        assertEquals(3, link.sent.size, "connect, the dead send, the next one: the dead send was not retried")
    }

    @Test
    fun link_s8_offline_errors_are_quiet() {
        connect()
        link.set(Behaviour.Offline)
        quiet(5)
        val status = client.linkStatus
        assertEquals(LinkState.LOST, status.state)
        assertEquals(5, status.unansweredSends)
        assertEquals(1, recorder.warnings.size, "one warning in 30 s whatever the number of sends")
        clock.advance(30.0)
        client.sendPosition(fix())
        assertEquals(2, recorder.warnings.size)
    }

    @Test
    fun link_s9_other_errors_surface() {
        connect()
        link.set(Behaviour.Other)
        val e = assertThrows(TransportException::class.java) { client.sendPosition(fix()) }
        assertTrue(e.message!!.contains("Permission denied"), e.message)
        val status = client.linkStatus
        assertEquals(LinkState.CONNECTED, status.state)
        assertEquals(0, status.unansweredSends)
    }

    @Test
    fun link_s11_replace_never_queue() {
        connect()
        link.set(Behaviour.Hold(300), Behaviour.Reply)
        val a = fix()
        val b = fix()
        val c = fix()
        val results = arrayOfNulls<SendResult>(3)
        val ta = thread { results[0] = client.sendPosition(a) }
        Thread.sleep(50)
        val tb = thread { results[1] = client.sendPosition(b) }
        Thread.sleep(50)
        val tc = thread { results[2] = client.sendPosition(c) }
        ta.join()
        tb.join()
        tc.join()
        assertNull(results[0]!!.accepted, "the held send returned unanswered")
        assertTrue(results[1]!!.skipped, "the older waiting position was replaced")
        assertEquals(true, results[2]!!.accepted, "the newest position went")
        assertEquals(3, link.sent.size, "connect, the held send, the newest: never the replaced one")
    }

    @Test
    fun link_s12_state_is_exposed() {
        connect()
        link.set(Behaviour.Silent)
        quiet(3)
        link.set(Behaviour.Reply)
        val back = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, back.link?.state)
        assertEquals(listOf(LinkState.CONNECTED, LinkState.DEGRADED, LinkState.LOST, LinkState.CONNECTED),
            recorder.states)
    }

    @Test
    fun link_s13_clock_jumps_are_ignored() {
        connect()
        clock.advance(3600.0)
        val later = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, later.link?.state)
        assertEquals(1, link.opens, "time alone never rebinds: only unanswered sends do")
        // The fake clock is the monotonic clock: an hour of it without a reply is an hour of silence, so the link is
        // lost. A wall clock change is never seen by the supervisor.
        link.set(Behaviour.Silent)
        client.sendPosition(fix())
        clock.advance(3600.0)
        val quiet = client.sendPosition(fix())
        assertEquals(LinkState.LOST, quiet.link?.state)
        assertEquals(1, quiet.link?.rebinds)
        assertEquals(2, link.opens)
    }

    @Test
    fun fiveSecondsOfSilenceMakeOneUnansweredSendLost() {
        connect()
        clock.advance(5.0)
        link.set(Behaviour.Silent)
        val r = client.sendPosition(fix())
        assertEquals(LinkState.LOST, r.link?.state, "lost at once, never degraded")
        assertEquals(1, r.link?.unansweredSends)
        assertEquals(1, r.link?.rebinds)
        assertEquals(2, link.opens)
        assertEquals(listOf(LinkState.CONNECTED, LinkState.LOST), recorder.states)
    }

    @Test
    fun link_s14_key_revoked() {
        connect()
        link.set(Behaviour.Refuse(Refusal(403, "key_revoked", null, "This key is revoked.")))
        repeat(2) {
            val e = assertThrows(RefusedException::class.java) { client.sendPosition(fix()) }
            assertEquals("key_revoked", e.reason)
            assertEquals(403, e.status)
        }
        val status = client.linkStatus
        assertEquals(LinkState.KEY_REVOKED, status.state)
        assertEquals(1, link.opens, "the link works, the key does not: no rebind")
        assertEquals(listOf(LinkState.CONNECTED, LinkState.KEY_REVOKED), recorder.states)
        link.set(Behaviour.Reply)
        val back = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTED, back.link?.state)
    }

    @Test
    fun link_s15_repeated_platform_signal() {
        connect()
        // The first report of a network is recorded, even during the grace.
        client.notifyNetworkChanged("100:cellular")
        clock.advance(3.1)
        link.set(Behaviour.Silent)
        quiet(3)
        assertEquals(2, link.opens)
        // The same network reported again, after the grace, changes nothing: the backoff holds.
        clock.advance(1.0)
        client.notifyNetworkChanged("100:cellular")
        client.sendPosition(fix())
        assertEquals(2, link.opens, "a repeated signal for the same network does not rebind")
        // Another network does.
        client.notifyNetworkChanged("101:wifi")
        client.sendPosition(fix())
        assertEquals(3, link.opens, "a new network rebinds at the next send")
        // Without an identity, every signal counts, as before.
        clock.advance(1.0)
        client.notifyNetworkChanged()
        client.sendPosition(fix())
        assertEquals(4, link.opens)
    }

    @Test
    fun aTransportFactoryOfTheAppReplacesTheSocket() {
        connect()
        val mine = FakeLink()
        client.setUdpTransportFactory { mine.make() }
        assertEquals(1, link.transports[0].closes, "the current socket is closed")
        val result = client.sendPosition(fix())
        assertEquals(true, result.accepted)
        assertEquals(1, mine.opens, "the next send opens a transport of the new kind")
        assertEquals(1, link.opens)
    }

    @Test
    fun beforeTheFirstReplyTheStateStaysConnectingThenLost() {
        // The silence counts from the first send, which itself has none.
        link.set(Behaviour.Silent)
        val r1 = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTING, r1.link?.state)
        clock.advance(2.5)
        val r2 = client.sendPosition(fix())
        assertEquals(LinkState.CONNECTING, r2.link?.state, "never degraded before the first reply")
        clock.advance(2.5)
        val r3 = client.sendPosition(fix())
        assertEquals(LinkState.LOST, r3.link?.state)
        assertEquals(listOf(LinkState.LOST), recorder.states)
    }

    @Test
    fun thePlatformErrorsAreClassified() {
        fun classOf(e: IOException) = UdpTransportFailure.classify(e)::class
        assertEquals(UdpTransportFailure.Offline::class,
            classOf(SocketException("sendto failed: ENETUNREACH (Network is unreachable)")))
        assertEquals(UdpTransportFailure.Offline::class, classOf(SocketException("Network is unreachable")))
        assertEquals(UdpTransportFailure.Offline::class, classOf(SocketException("sendto failed: EPERM (Operation not permitted)")))
        assertEquals(UdpTransportFailure.Offline::class, classOf(UnknownHostException("udp.safesky-network.com")))
        assertEquals(UdpTransportFailure.Offline::class, classOf(PortUnreachableException("ICMP Port Unreachable")))
        assertEquals(UdpTransportFailure.DeadSocket::class, classOf(SocketException("Socket is closed")))
        assertEquals(UdpTransportFailure.DeadSocket::class,
            classOf(SocketException("sendto failed: EBADF (Bad file descriptor)")))
        assertEquals(UdpTransportFailure.Other::class, classOf(SocketException("Permission denied")))
        assertEquals(UdpTransportFailure.Other::class, classOf(BindException("Address already in use")))
    }
}
