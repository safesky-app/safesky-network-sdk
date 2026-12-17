package app.safesky.network

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Link supervision (API specification 4.8): keeps the UDP link alive in flight.
//
// The only proof the link works is a reply from the server. Five seconds without a reply, noticed at an unanswered
// send, rebind the socket (close, resolve the host again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
// reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
// counted. The app reads the state instead of catching a stream of errors.
//
// [LinkSupervisor] is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
// sdk/README.md run deterministically. The client owns one and drives it at every send.

/** The state of the UDP link, as the client sees it from the replies of the API. */
enum class LinkState {
    /** No reply yet since the client started. */
    CONNECTING,
    /** The last send was answered. */
    CONNECTED,
    /** Sends went unanswered, under five seconds of silence since the last reply. */
    DEGRADED,
    /** Five seconds without a reply; the client rebinds the socket with a backoff. */
    LOST,
    /**
     * The API answered that the key is revoked or suspended: the link works, the key does not. Replace the key in
     * the SafeSky Network Developer Portal.
     */
    KEY_REVOKED,
}

/** The link as the client sees it: the state and the counters behind it. */
data class LinkStatus @JvmOverloads constructor(
    val state: LinkState,
    /** Consecutive sends without a reply. */
    val unansweredSends: Int = 0,
    /** Rebinds of the socket since the last reply. */
    val rebinds: Int = 0,
    /** Seconds since the last reply, null before the first one. */
    val secondsSinceLastReply: Double? = null,
)

/**
 * The parameters of link supervision. The defaults are those of the specification, identical in every library;
 * change them only with a reason (a device that needs a shorter reply wait, a test).
 *
 * @param silenceBeforeRebind seconds without a reply (since the last reply or, before any reply, since the first
 *   send) after which an unanswered send makes the link lost and rebinds the socket.
 * @param minRebindInterval seconds between the first rebind and the next one; doubles up to [maxRebindInterval].
 * @param maxRebindInterval cap of the seconds between two rebinds.
 * @param rebindJitter random seconds added to each interval, so that many devices do not rebind together.
 * @param rebindTimeout seconds a rebind (resolving the host and binding) may take before it counts as failed.
 * @param startupGrace seconds after the first send during which [Client.notifyNetworkChanged] is ignored
 *   (phones emit a spurious connectivity event right after start).
 * @param offlineWarningInterval seconds between two offline warnings.
 */
data class LinkSupervisionOptions @JvmOverloads constructor(
    val silenceBeforeRebind: Double = 5.0,
    val minRebindInterval: Double = 5.0,
    val maxRebindInterval: Double = 30.0,
    val rebindJitter: Double = 1.0,
    val rebindTimeout: Double = 10.0,
    val startupGrace: Double = 3.0,
    val offlineWarningInterval: Double = 30.0,
) {
    init {
        require(minRebindInterval >= 0 && maxRebindInterval >= minRebindInterval) { "rebind intervals: 0 <= min <= max" }
        require(silenceBeforeRebind >= 0 && rebindJitter >= 0 && rebindTimeout >= 0 && startupGrace >= 0 &&
            offlineWarningInterval >= 0) {
            "link supervision: no negative duration"
        }
    }
}

/**
 * What the app wants to hear from the link: every state change, and the rate limited offline warnings. Both are
 * called on the thread that sends; hand the value to the main thread yourself to touch the UI.
 */
class LinkObserver @JvmOverloads constructor(
    val stateChanged: ((LinkState) -> Unit)? = null,
    val warning: ((String) -> Unit)? = null,
)

/**
 * How a UDP transport failed, in the three classes of the specification. A [UdpTransport] of your own throws one
 * of these when it knows the class; any other [IOException] is classified from its text by [classify].
 */
sealed class UdpTransportFailure(message: String) : IOException(message) {
    /** No network can carry the datagram now: quiet, counts as unanswered. */
    class Offline(message: String) : UdpTransportFailure(message)

    /** The socket itself is gone (the system closed it): rebind at once. */
    class DeadSocket(message: String) : UdpTransportFailure(message)

    /** Anything else: raised to the caller. */
    class Other(message: String) : UdpTransportFailure(message)

    companion object {
        private val OFFLINE = listOf(
            "network is unreachable", "enetunreach", "network is down", "enetdown", "no route to host",
            "ehostunreach", "host is down", "ehostdown", "cannot assign requested address", "eaddrnotavail",
            "connection refused", "econnrefused", "connection reset", "econnreset", "operation not permitted",
            "eperm", "timed out", "etimedout", "eagain", "resource temporarily unavailable",
        )
        private val DEAD = listOf(
            "socket is closed", "socket closed", "bad file descriptor", "ebadf", "socket is not connected",
            "not connected", "enotconn", "broken pipe", "epipe", "ecanceled", "enotsock",
        )

        /**
         * The three classes of the specification, from the platform's exceptions. The JVM gives no errno, so the
         * text of the message decides (Android writes the errno name in it, for example `sendto failed: ENETUNREACH`).
         */
        fun classify(e: IOException): UdpTransportFailure {
            if (e is UdpTransportFailure) return e
            val text = "UDP: $e"
            val m = (e.message ?: "").lowercase(Locale.ROOT)
            return when {
                e is PortUnreachableException || e is UnknownHostException || e is NoRouteToHostException ||
                    e is SocketTimeoutException -> Offline(text)
                OFFLINE.any { it in m } -> Offline(text)
                DEAD.any { it in m } -> DeadSocket(text)
                else -> Other(text)
            }
        }
    }
}

/**
 * One UDP flow to the API. [DatagramTransport] is the real one, a plain [DatagramSocket] on the default route;
 * a platform layer supplies another through [Client.setUdpTransportFactory] (the Android library binds the
 * socket to the cellular network when the default route has no internet); tests inject a fake.
 *
 * The client calls these one at a time, under its own lock, and opens a transport through [open] within the
 * rebind limit on a helper thread. A transport is used for one flow: once the client closes it, it is never
 * opened again.
 */
interface UdpTransport {
    /** Resolves the host and binds a socket on a new local port. Throws an [IOException]. */
    fun open()

    /**
     * Sends one datagram. Throws an [IOException], classified by [UdpTransportFailure.classify]: throw a
     * [UdpTransportFailure.DeadSocket] when the socket can never work again (the network it is bound to is
     * gone), so the client replaces it at once.
     */
    fun send(datagram: ByteArray)

    /** The next datagram received, or null when none came within [timeoutMillis]. */
    fun receive(timeoutMillis: Int): ByteArray?

    /** Drops late replies to an earlier datagram. */
    fun drain()

    fun close()
}

/**
 * The default transport: a [DatagramSocket] on an ephemeral port, on the default route of the system, the host
 * resolved at [open]. A platform layer gives it back to [Client.setUdpTransportFactory] when it detaches.
 */
class DatagramTransport(private val address: UdpAddress) : UdpTransport {
    private var socket: DatagramSocket? = null
    private var target: InetSocketAddress? = null
    private val buffer = ByteArray(65535)

    override fun open() {
        // Resolved at every open: a rebind after a network change never reuses a stale address.
        target = InetSocketAddress(InetAddress.getByName(address.host), address.port)
        socket = DatagramSocket()
    }

    override fun send(datagram: ByteArray) {
        val s = socket ?: throw UdpTransportFailure.DeadSocket("UDP: the socket is closed")
        s.send(DatagramPacket(datagram, datagram.size, target))
    }

    override fun receive(timeoutMillis: Int): ByteArray? {
        val s = socket ?: throw UdpTransportFailure.DeadSocket("UDP: the socket is closed")
        s.soTimeout = maxOf(1, timeoutMillis)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            s.receive(packet)
            buffer.copyOf(packet.length)
        } catch (e: SocketTimeoutException) {
            null
        }
    }

    override fun drain() {
        val s = socket ?: return
        s.soTimeout = 1
        try {
            while (true) s.receive(DatagramPacket(buffer, buffer.size))
        } catch (e: IOException) {
            // Nothing left to read.
        }
    }

    override fun close() {
        socket?.close()
        socket = null
        target = null
    }
}

/**
 * Opens a transport within [limitSeconds] on a helper thread, because resolving the host can block for long on
 * a phone without coverage. Returns null when the open failed or overran; a transport that opens after the
 * limit is closed, never leaked.
 */
internal fun openWithin(limitSeconds: Double, factory: () -> UdpTransport, onFailure: (IOException) -> Unit): UdpTransport? {
    val lock = Any()
    var opened: UdpTransport? = null
    var abandoned = false
    var failure: IOException? = null
    val done = CountDownLatch(1)
    val worker = Thread({
        try {
            val transport = factory()
            transport.open()
            synchronized(lock) {
                if (abandoned) transport.close() else opened = transport
            }
        } catch (e: IOException) {
            synchronized(lock) { failure = e }
        } catch (e: RuntimeException) {
            synchronized(lock) { failure = IOException(e.toString(), e) }
        } finally {
            done.countDown()
        }
    }, "safesky-network-open")
    worker.isDaemon = true
    worker.start()
    val inTime = done.await(maxOf(1L, (limitSeconds * 1000).toLong()), TimeUnit.MILLISECONDS)
    synchronized(lock) {
        if (!inTime) {
            abandoned = true
            onFailure(UdpTransportFailure.Offline("UDP: no network path to the API after $limitSeconds s"))
            return null
        }
        failure?.let {
            onFailure(UdpTransportFailure.classify(it))
            return null
        }
        return opened
    }
}

/** The state machine of link supervision. Times are a monotonic clock in nanoseconds. Thread safe. */
internal class LinkSupervisor(val options: LinkSupervisionOptions) {
    var state: LinkState = LinkState.CONNECTING
        private set
    var unanswered = 0
        private set
    var rebinds = 0
        private set
    private var lastReplyAt: Long? = null
    private var nextRebindAt: Long? = null
    private var firstSendAt: Long? = null
    private var rebindRequested = false
    private var lastWarningAt: Long? = null
    private var lastNetworkId: String? = null

    /** Marks a send about to go; the startup grace counts from the first one. */
    @Synchronized
    fun noteSend(now: Long) {
        if (firstSendAt == null) firstSendAt = now
    }

    /**
     * Whether the socket must be rebound now: a platform signal asked for it, or the link is lost and the backoff
     * allows another attempt.
     */
    @Synchronized
    fun rebindDue(now: Long): Boolean {
        if (rebindRequested) return true
        if (state != LinkState.LOST) return false
        val next = nextRebindAt ?: return true
        return now - next >= 0
    }

    /**
     * Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and so
     * on, plus [jitter] seconds.
     */
    @Synchronized
    fun noteRebind(now: Long, jitter: Double) {
        rebindRequested = false
        rebinds += 1
        val base = minOf(options.minRebindInterval * Math.pow(2.0, (rebinds - 1).toDouble()), options.maxRebindInterval)
        nextRebindAt = now + (maxOf(base + jitter, 0.0) * 1e9).toLong()
    }

    /** A reply came back: the link works. Returns the new state when it changed. */
    @Synchronized
    fun noteReply(now: Long, keyRevoked: Boolean = false): LinkState? {
        unanswered = 0
        rebinds = 0
        nextRebindAt = null
        rebindRequested = false
        lastReplyAt = now
        return transition(if (keyRevoked) LinkState.KEY_REVOKED else LinkState.CONNECTED)
    }

    /**
     * A send got no reply (or could not leave). The silence is the time since the last reply or, before any
     * reply, since the first send: at five seconds of it the link is lost. Returns the new state when it changed.
     */
    @Synchronized
    fun noteUnanswered(now: Long): LinkState? {
        unanswered += 1
        val since = lastReplyAt ?: firstSendAt ?: now
        if ((now - since) / 1e9 >= options.silenceBeforeRebind) return transition(LinkState.LOST)
        // Before the first reply the client is still connecting, not degraded.
        if (lastReplyAt == null && state == LinkState.CONNECTING) return null
        return transition(LinkState.DEGRADED)
    }

    /**
     * The platform says the network changed. Ignored during the startup grace and before the first send, and
     * when [networkId] names the network of the previous signal (the same network reported again, as Android
     * does at every change of its capabilities). Returns whether it was taken into account.
     */
    @Synchronized
    fun noteNetworkChanged(now: Long, networkId: String? = null): Boolean {
        if (networkId != null) {
            // The identity is recorded even during the grace: the same network reported later is still a repeat.
            if (networkId == lastNetworkId) return false
            lastNetworkId = networkId
        }
        val first = firstSendAt ?: return false
        if ((now - first) / 1e9 < options.startupGrace) return false
        rebinds = 0
        nextRebindAt = null
        rebindRequested = true
        return true
    }

    /** Whether an offline warning may be emitted now (one per `offlineWarningInterval`). */
    @Synchronized
    fun shouldWarn(now: Long): Boolean {
        val last = lastWarningAt
        if (last != null && (now - last) / 1e9 < options.offlineWarningInterval) return false
        lastWarningAt = now
        return true
    }

    @Synchronized
    fun status(now: Long): LinkStatus =
        LinkStatus(state, unanswered, rebinds, lastReplyAt?.let { (now - it) / 1e9 })

    private fun transition(new: LinkState): LinkState? {
        if (new == state) return null
        state = new
        return new
    }
}
