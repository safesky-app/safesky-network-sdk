package app.safesky.network

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.TreeMap
import java.util.UUID
import java.util.logging.Logger
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * A client of the SafeSky Network API (API specification 4.7) for one API key.
 *
 * Two calls cover most integrations: [sendPosition] sends the position of one aircraft and returns the traffic
 * around it, over UDP (binary by default) or HTTPS; [getTraffic] returns the traffic around a point, over HTTPS.
 * Signing, retries, waiting when the API asks for it, splitting of UDP replies, the one second cadence per
 * aircraft and the supervision of the UDP link in flight (specification 4.8) are handled here, so an integration
 * built on this client behaves as the technical check expects and keeps working on an unstable cellular link.
 *
 * Every call blocks until it is done. On Android, call the client from a background thread, never from the
 * main thread. One client may be shared by several threads: UDP sends are serialised, and a newer position of
 * an aircraft replaces one still waiting.
 *
 * @param apiKey the key from the SafeSky Network Developer Portal, `ssn_test_` (sandbox) or `ssn_live_` (production).
 *   The prefix picks the addresses.
 * @param transport [Transport.UDP] (default, for devices in the air) or [Transport.HTTPS] (for servers), used by
 *   [sendPosition] unless a call says otherwise.
 * @param udpLayout [UdpLayout.BINARY] (default, the smallest datagram) or [UdpLayout.TEXT] (readable, for
 *   debugging).
 * @param baseUrl overrides the HTTPS address, for example `http://localhost:8090` for a local API.
 * @param udpAddress overrides the UDP address.
 * @param timeout seconds to wait for an HTTPS answer.
 * @param udpReplyTimeout seconds to wait for the UDP replies.
 * @param maxRetries retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error.
 * @param minInterval seconds between two positions of the same aircraft. Faster positions are not sent.
 * @param linkSupervision the parameters of link supervision; the defaults are those of the specification.
 */
class Client @JvmOverloads constructor(
    apiKey: String,
    val transport: Transport = Transport.UDP,
    val udpLayout: UdpLayout = UdpLayout.BINARY,
    baseUrl: String? = null,
    udpAddress: UdpAddress? = null,
    val timeout: Double = 10.0,
    val udpReplyTimeout: Double = 1.5,
    val maxRetries: Int = 3,
    val minInterval: Double = 1.0,
    val linkSupervision: LinkSupervisionOptions = LinkSupervisionOptions(),
) : Closeable {

    /** The key identifier, the only value derived from the key that travels. */
    val kid: String
    val baseUrl: String
    val udpAddress: UdpAddress

    private val httpKey: ByteArray
    private val udpKey: ByteArray
    private val kidBytes: ByteArray
    private val lastSent = HashMap<String, Sent>()
    private val udpLock = Any()
    private var udpTransport: UdpTransport? = null
    private val link = LinkSupervisor(linkSupervision)
    @Volatile private var observer = LinkObserver()
    @Volatile private var sendCheck: (() -> String?)? = null
    private val waiting = HashMap<String, Long>()
    private var tickets = 0L

    // Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
    @Volatile private var clock: () -> Long = { System.nanoTime() }
    @Volatile private var transportFactory: (UdpAddress) -> UdpTransport = { DatagramTransport(it) }
    @Volatile private var jitter: (Double) -> Double = { if (it > 0) Math.random() * it else 0.0 }

    private class Sent(val at: Long, val lastUpdate: Long, val traffic: List<TrafficItem>,
                       val advisories: List<TrafficItem>)

    init {
        require(apiKey.startsWith("ssn_test_") || apiKey.startsWith("ssn_live_")) {
            "apiKey: a SafeSky Network API key starts with ssn_test_ or ssn_live_"
        }
        require(maxRetries >= 0) { "maxRetries: 0 or more" }
        val addresses = if (apiKey.startsWith("ssn_test_")) SANDBOX else PRODUCTION
        kid = Signing.deriveKid(apiKey)
        kidBytes = Signing.kidBytes(apiKey)
        httpKey = Signing.deriveKey(apiKey, Signing.INFO_HTTP)
        udpKey = Signing.deriveKey(apiKey, Signing.INFO_UDP)
        this.baseUrl = (baseUrl ?: addresses.baseUrl).trimEnd('/')
        this.udpAddress = udpAddress ?: addresses.udp
    }

    // ------------------------------------------------------------ public calls

    /**
     * Sends one position and returns the traffic around it.
     *
     * Over UDP, no answer is not an error: `accepted` is then null, `link` says how the link is doing, and the
     * next position simply follows. A refusal throws [RefusedException]. [radius] and [altitudeDelta] (metres)
     * tune the traffic returned over HTTPS. Throws [IllegalArgumentException] when the position cannot be valid.
     */
    @JvmOverloads
    fun sendPosition(position: Position, transport: Transport? = null, radius: Int? = null,
                     altitudeDelta: Int? = null): SendResult {
        val p = position.stamped()
        p.validate()
        sendCheck?.invoke()?.let { platformWarning(it) }
        val via = transport ?: this.transport
        skip(p)?.let {
            return SendResult(accepted = null, traffic = it.traffic, transport = via, skipped = true,
                link = if (via == Transport.UDP) linkStatus else null, advisories = it.advisories)
        }
        val result = if (via == Transport.UDP) {
            sendUdp(p)
        } else {
            val answer = request("POST", "/v1/positions",
                query(listOf("radius" to radius, "altitude_delta" to altitudeDelta)), p.toJson())
            val (traffic, advisories) = TrafficItem.apart(items(answer["traffic"]), items(answer["advisories"]))
            SendResult(accepted = answer["accepted"] == true, traffic = traffic, transport = Transport.HTTPS,
                advisories = advisories)
        }
        if (!result.skipped) {
            synchronized(lastSent) {
                lastSent[p.id] = Sent(clock(), p.lastUpdate!!, result.traffic, result.advisories)
            }
        }
        return result
    }

    // ------------------------------------------------------------ the link

    /** The UDP link as the client sees it from the replies of the API (specification 4.8). */
    val linkStatus: LinkStatus get() = link.status(clock())

    /**
     * Registers what the app wants to hear: every change of [LinkState], and the rate limited offline warnings.
     * Replaces the previous observer.
     */
    fun setLinkObserver(observer: LinkObserver) {
        this.observer = observer
    }

    /**
     * Tells the client that the network changed (a new cell, Wi-Fi to cellular, airplane mode off): the next
     * send rebinds the socket first, whatever the backoff. Ignored during the startup grace.
     *
     * On Android, the Android library (`safesky-network-android`) calls this for you from the system's network
     * callback. If you call it yourself, pass [networkId], a value that identifies the network the system
     * reported (its handle and its transport): the same network reported again is then ignored, so a callback
     * that fires at every change of capabilities does not rebind a working socket. Without [networkId] every
     * call counts.
     */
    @JvmOverloads
    fun notifyNetworkChanged(networkId: String? = null) {
        link.noteNetworkChanged(clock(), networkId)
    }

    /**
     * Replaces how the client opens its UDP socket: [factory] makes one [UdpTransport] per flow, from the UDP
     * address of the API. The current socket is closed, so the next send opens a transport of the new kind. For
     * platform layers (the Android library binds the socket to the cellular network when the default route has
     * no internet); an app on the default route needs nothing here.
     */
    /**
     * Registers a check run on the sending thread before every position goes out, for what no socket logic can
     * fix: a platform layer tells the app that the system is about to stop it. A message it returns goes to the
     * link observer's `warning` and to the log at once, outside the rate limit of the offline warnings; null
     * means nothing to say. The Android library (`safesky-network-android`) installs its background check with
     * it: one warning per stay in the background without a foreground service. Pass null to remove the check.
     */
    fun setSendCheck(check: (() -> String?)?) {
        sendCheck = check
    }

    fun setUdpTransportFactory(factory: (UdpAddress) -> UdpTransport) {
        synchronized(udpLock) {
            transportFactory = factory
            udpTransport?.close()
            udpTransport = null
        }
    }

    /** The shared link scenarios inject the clock, the transport and the jitter here. */
    internal fun useTestHooks(clock: () -> Long, transportFactory: (UdpAddress) -> UdpTransport,
                              jitter: (Double) -> Double) {
        this.clock = clock
        this.transportFactory = transportFactory
        this.jitter = jitter
    }

    /**
     * Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500. One
     * refused position never fails the others: it is listed in `refused` with its index.
     */
    fun sendPositions(positions: Iterable<Position>): BatchResult {
        val stamped = positions.map { it.stamped() }
        for (p in stamped) p.validate()
        sendCheck?.invoke()?.let { platformWarning(it) }
        var accepted = 0
        val refused = ArrayList<RefusedPosition>()
        var start = 0
        while (start < stamped.size) {
            val chunk = stamped.subList(start, minOf(start + MAX_BATCH, stamped.size))
            val answer = request("POST", "/v1/positions", "", chunk.map { it.toJson() })
            accepted += (answer["accepted_count"] as? Number)?.toInt() ?: 0
            for (r in answer["refused"] as? List<*> ?: emptyList<Any?>()) {
                val d = r as? Map<*, *> ?: continue
                refused.add(RefusedPosition(
                    index = start + ((d["index"] as? Number)?.toInt() ?: 0),
                    id = d["id"] as? String,
                    reason = d["reason"] as? String ?: "",
                    field = d["field"] as? String,
                    message = d["message"] as? String ?: "",
                ))
            }
            start += MAX_BATCH
        }
        return BatchResult(acceptedCount = accepted, refused = refused)
    }

    /**
     * The traffic around a point, [radius] in metres (the API applies its default and maximum).
     *
     * [ids] are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most):
     * they stay out of the answer, as in the reply to a position. Throws [IllegalArgumentException] when there
     * are more than [MAX_TRAFFIC_IDS] or one of them cannot be an id.
     */
    @JvmOverloads
    fun getTraffic(latitude: Double, longitude: Double, radius: Int? = null, altitudeMin: Int? = null,
                   altitudeMax: Int? = null, ids: List<String>? = null): TrafficResult =
        traffic(query(listOf("lat" to latitude, "lng" to longitude, "radius" to radius,
            "altitude_min" to altitudeMin, "altitude_max" to altitudeMax, "id" to ids(ids))))

    /** The traffic in a bounding box (of any size); [ids] as in [getTraffic]. */
    @JvmOverloads
    fun getTrafficInBox(minLatitude: Double, minLongitude: Double, maxLatitude: Double, maxLongitude: Double,
                        altitudeMin: Int? = null, altitudeMax: Int? = null, ids: List<String>? = null): TrafficResult {
        val bbox = listOf(minLongitude, minLatitude, maxLongitude, maxLatitude).joinToString(",") { text(it) }
        return traffic(query(listOf("bbox" to bbox, "altitude_min" to altitudeMin, "altitude_max" to altitudeMax,
            "id" to ids(ids))))
    }

    /** The API's public health answer. Needs no signature, and is not retried. */
    fun health(): Map<String, Any?> {
        val what = "GET /v1/network/health"
        val connection = try {
            (URL("$baseUrl/v1/network/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = millis(timeout)
                readTimeout = millis(timeout)
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
            }
        } catch (e: IOException) {
            throw transportError(what, e)
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                readAll(connection.errorStream)
                throw TransportException("$what: HTTP $status")
            }
            return jsonObject(readAll(connection.inputStream), connection.getHeaderField("Content-Encoding"), what)
        } catch (e: IOException) {
            connection.disconnect()
            throw transportError(what, e)
        }
    }

    /** Closes the UDP socket. The client can still be used: a new socket is opened when needed. */
    override fun close() {
        synchronized(udpLock) {
            udpTransport?.close()
            udpTransport = null
        }
    }

    // ------------------------------------------------------------ cadence

    /**
     * The last send (its traffic and advisories) when this position must not be sent: same aircraft less than
     * [minInterval] ago, or a fix that is not newer than the last one sent (the API would drop both).
     */
    private fun skip(p: Position): Sent? {
        val last = synchronized(lastSent) { lastSent[p.id] } ?: return null
        val elapsed = (clock() - last.at) / 1e9
        if (elapsed < minInterval || p.lastUpdate!! <= last.lastUpdate) {
            LOG.fine("position of ${p.id} not sent: less than ${minInterval}s after the previous one")
            return last
        }
        return null
    }

    // ------------------------------------------------------------ HTTPS

    private fun items(value: Any?): List<TrafficItem> =
        (value as? List<*> ?: emptyList<Any?>()).map {
            @Suppress("UNCHECKED_CAST")
            TrafficItem.fromJson(it as Map<String, Any?>)
        }

    private fun traffic(query: String): TrafficResult {
        val answer = request("GET", "/v1/traffic", query, null)
        @Suppress("UNCHECKED_CAST")
        val limits = answer["limits"] as? Map<String, Any?> ?: emptyMap()
        val (traffic, advisories) = TrafficItem.apart(items(answer["traffic"]), items(answer["advisories"]))
        return TrafficResult(traffic = traffic, limits = limits, advisories = advisories)
    }

    private fun request(method: String, path: String, query: String, body: Any?): Map<String, Any?> {
        var raw = if (body == null) ByteArray(0) else Json.write(body).toByteArray(Charsets.UTF_8)
        val gzipped = raw.size > GZIP_ABOVE_BYTES
        if (gzipped) raw = gzip(raw)
        val url = URL(baseUrl + path + if (query.isNotEmpty()) "?$query" else "")
        val host = hostHeader(url)
        val what = "$method $path"
        var attempt = 0
        while (true) {
            // A new date and nonce for every attempt: a nonce is accepted once.
            val date = nowIso()
            val nonce = UUID.randomUUID().toString()
            val canonical = Signing.canonicalRequest(method, path, query, host, date, nonce, raw)
            var connection: HttpURLConnection? = null
            try {
                connection = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = millis(timeout)
                    readTimeout = millis(timeout)
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Authorization",
                        Signing.authorizationHeader(kid, Signing.signHttp(httpKey, canonical)))
                    setRequestProperty("X-SS-Date", date)
                    setRequestProperty("X-SS-Nonce", nonce)
                    setRequestProperty("X-SS-Alg", Signing.ALGORITHM)
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("Accept-Encoding", "gzip")
                    setRequestProperty("User-Agent", USER_AGENT)
                    if (body != null) setRequestProperty("Content-Type", "application/json")
                    if (gzipped) setRequestProperty("Content-Encoding", "gzip")
                }
                if (method == "POST") {
                    // A fixed length body is never resent by the platform on its own: every resend is
                    // signed again with a new nonce, here.
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(raw.size)
                    connection.outputStream.use { it.write(raw) }
                }
                val status = connection.responseCode
                val encoding = connection.getHeaderField("Content-Encoding")
                if (status in 200..299) {
                    return jsonObject(readAll(connection.inputStream), encoding, what)
                }
                val answer = try {
                    jsonObject(readAll(connection.errorStream), encoding, what)
                } catch (e: SafeSkyNetworkException) {
                    emptyMap()
                }
                val refusal = Refusal(
                    status = status,
                    reason = answer["reason"] as? String ?: "http_$status",
                    field = answer["field"] as? String,
                    message = answer["message"] as? String ?: (connection.responseMessage ?: ""),
                )
                when {
                    status == 429 -> {
                        val retryAfter = retryAfter(connection.getHeaderField("Retry-After"))
                        if (attempt >= maxRetries) throw RateLimitedException(refusal, retryAfter)
                        val wait = retryAfter ?: backoff(attempt)
                        LOG.info("rate limited (${refusal.reason}), waiting ${"%.1f".format(Locale.ROOT, wait)}s as asked")
                        sleep(wait)
                    }
                    status == 502 || status == 503 || status == 504 -> {
                        if (attempt >= maxRetries) {
                            throw TransportException("$what: HTTP $status after ${attempt + 1} attempts")
                        }
                        sleep(backoff(attempt))
                    }
                    // Other refusals are final: retrying the same message would be refused again.
                    else -> throw RefusedException(refusal)
                }
            } catch (e: IOException) {
                connection?.disconnect()
                if (isCertificateFailure(e)) throw transportError(what, e) // retrying will not help
                if (attempt >= maxRetries) throw transportError(what, e)
                sleep(backoff(attempt))
            }
            attempt++
        }
    }

    // ------------------------------------------------------------ UDP

    /**
     * One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
     * aircraft replaces it (the older returns `skipped`), so positions never pile up behind a slow link.
     */
    private fun sendUdp(p: Position): SendResult {
        val datagram = if (udpLayout == UdpLayout.BINARY) Codec.binaryDatagram(kidBytes, udpKey, p)
        else Codec.textDatagram(kid, udpKey, p)
        val ticket = synchronized(waiting) {
            tickets += 1
            waiting[p.id] = tickets
            tickets
        }
        synchronized(udpLock) {
            val mine = synchronized(waiting) {
                if (waiting[p.id] == ticket) {
                    waiting.remove(p.id)
                    true
                } else {
                    false
                }
            }
            if (!mine) {
                val last = synchronized(lastSent) { lastSent[p.id] }
                return SendResult(accepted = null, traffic = last?.traffic ?: emptyList(), transport = Transport.UDP,
                    skipped = true, link = linkStatus, advisories = last?.advisories ?: emptyList())
            }
            link.noteSend(clock())
            // A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
            if (link.rebindDue(clock()) && !rebind()) return unanswered()
            val t = openIfNeeded() ?: return unanswered()
            try {
                t.drain()
                t.send(datagram)
            } catch (e: IOException) {
                when (val failure = UdpTransportFailure.classify(e)) {
                    is UdpTransportFailure.Offline -> {
                        warn(failure.message ?: "UDP: offline")
                        return unanswered()
                    }
                    is UdpTransportFailure.DeadSocket -> {
                        // The socket itself is gone (the system closed it): a fresh one at once, outside the
                        // backoff. This send counts as unanswered; the next one goes out on the new socket.
                        warn(failure.message ?: "UDP: dead socket")
                        replaceTransport()
                        return unanswered(recover = false)
                    }
                    is UdpTransportFailure.Other ->
                        throw TransportException("UDP ${udpAddress.host}:${udpAddress.port}: ${failure.message}", e)
                }
            }
            val replies = TreeMap<Int, Codec.Reply>()
            var total: Int? = null
            val deadline = clock() + (udpReplyTimeout * 1e9).toLong()
            while (total == null || replies.size < total) {
                val remaining = (deadline - clock()) / 1_000_000
                if (remaining <= 0) break
                val data = try {
                    t.receive(remaining.toInt())
                } catch (e: IOException) {
                    LOG.fine("UDP receive failed: $e")
                    null
                } ?: break
                val reply = try {
                    Codec.decodeReply(data)
                } catch (e: IllegalArgumentException) {
                    LOG.fine("ignored a datagram that is not a reply")
                    continue
                }
                reply.refusal?.let { refusal ->
                    // A refusal is a reply: the link works. A revoked key is told apart for the app.
                    changed(link.noteReply(clock(), keyRevoked = refusal.reason == "key_revoked"))
                    throw RefusedException(refusal)
                }
                replies[reply.index] = reply
                total = reply.total
            }
            if (replies.isEmpty()) return unanswered()
            changed(link.noteReply(clock()))
            // The datagrams keep an advisory among the items, told apart by its type: apart here, as over HTTPS.
            val (traffic, advisories) = TrafficItem.apart(replies.values.flatMap { it.items })
            return SendResult(accepted = true, traffic = traffic, transport = Transport.UDP, link = linkStatus,
                advisories = advisories)
        }
    }

    /**
     * The outcome of a send that got no reply: counted, never an error. When this unanswered send is the one
     * that makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so the
     * next position goes out on a fresh one without waiting for another send. Called under [udpLock].
     */
    private fun unanswered(recover: Boolean = true): SendResult {
        changed(link.noteUnanswered(clock()))
        if (recover && link.rebindDue(clock())) rebind()
        return SendResult(accepted = null, traffic = emptyList(), transport = Transport.UDP, link = linkStatus)
    }

    /** A rebind decided by the supervisor: counted for the backoff, then the flow is replaced. */
    private fun rebind(): Boolean {
        link.noteRebind(clock(), jitter(linkSupervision.rebindJitter))
        return replaceTransport()
    }

    /** Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new. */
    private fun replaceTransport(): Boolean {
        udpTransport?.close()
        udpTransport = null
        return openIfNeeded() != null
    }

    /**
     * The current flow, or a new one when there is none. An open that fails or overruns the rebind limit leaves
     * no flow: the send counts as unanswered and the next attempt follows the backoff.
     */
    private fun openIfNeeded(): UdpTransport? {
        udpTransport?.let { return it }
        val factory = transportFactory
        val address = udpAddress
        val opened = openWithin(linkSupervision.rebindTimeout, { factory(address) }) { failure ->
            warn(failure.message ?: "UDP: the socket could not be opened")
        }
        udpTransport = opened
        return opened
    }

    private fun changed(state: LinkState?) {
        if (state != null) observer.stateChanged?.invoke(state)
    }

    private fun warn(message: String) {
        if (link.shouldWarn(clock())) {
            LOG.warning(message)
            observer.warning?.invoke(message)
        }
    }

    /** A warning of the platform check: once is decided by the check itself, so it is never rate limited here. */
    private fun platformWarning(message: String) {
        LOG.warning(message)
        observer.warning?.invoke(message)
    }

    companion object {
        const val MAX_BATCH = 500
        /** The ids one traffic query may leave out (API: GET /v1/traffic, `id`). */
        const val MAX_TRAFFIC_IDS = 50
        const val GZIP_ABOVE_BYTES = 1024
        const val USER_AGENT = "safesky-network-kotlin/$VERSION"

        private val LOG: Logger = Logger.getLogger("app.safesky.network")

        /** The X-SS-Date format: ISO 8601 UTC with milliseconds, for example 2026-11-15T12:00:00.000Z. */
        internal fun nowIso(): String {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            format.timeZone = TimeZone.getTimeZone("UTC")
            return format.format(Date())
        }

        /** The Host header as the platform sends it: the host, and the port when it is not the default. */
        internal fun hostHeader(url: URL): String =
            if (url.port == -1 || url.port == url.defaultPort) url.host else "${url.host}:${url.port}"

        private fun text(value: Any): String = if (value is Double) Json.formatDouble(value) else value.toString()

        /** The `id` query value: your own aircraft's ids joined with commas, or null when there are none. */
        internal fun ids(ids: List<String>?): String? {
            if (ids.isNullOrEmpty()) return null
            require(ids.size <= MAX_TRAFFIC_IDS) { "ids: at most $MAX_TRAFFIC_IDS ids in one traffic query" }
            for (one in ids) {
                require(one.length in 1..20 && one.all { it.code in 0x21..0x7E && it != ',' }) {
                    "ids: each id is 1 to 20 printable ASCII characters without spaces or commas"
                }
            }
            return ids.joinToString(",")
        }

        /** A query string, the values percent encoded as Python's `quote(value, safe=",.-")` does. */
        internal fun query(params: List<Pair<String, Any?>>): String =
            params.filter { it.second != null }.joinToString("&") { "${it.first}=${encode(text(it.second!!))}" }

        private fun encode(value: String): String {
            val out = StringBuilder()
            for (b in value.toByteArray(Charsets.UTF_8)) {
                val c = b.toInt() and 0xff
                if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                    c == '_'.code || c == '.'.code || c == '-'.code || c == '~'.code || c == ','.code) {
                    out.append(c.toChar())
                } else {
                    out.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0xf])
                }
            }
            return out.toString()
        }

        private fun millis(seconds: Double): Int = maxOf(1L, (seconds * 1000).toLong()).toInt()

        private fun sleep(seconds: Double) {
            if (seconds > 0) Thread.sleep((seconds * 1000).toLong())
        }

        internal fun retryAfter(value: String?): Double? {
            val v = value?.trim()?.toDoubleOrNull() ?: return null
            if (v.isNaN()) return null
            return minOf(maxOf(v, 0.0), 300.0)
        }

        /** 1, 2, 4 seconds and so on, with jitter so that many devices do not retry together. */
        internal fun backoff(attempt: Int): Double =
            minOf(Math.pow(2.0, attempt.toDouble()), 30.0) * (0.5 + Math.random() / 2)

        private fun gzip(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            return out.toByteArray()
        }

        private fun readAll(stream: InputStream?): ByteArray {
            if (stream == null) return ByteArray(0)
            return stream.use { it.readBytes() }
        }

        private fun jsonObject(data: ByteArray, encoding: String?, what: String): Map<String, Any?> {
            val bytes = if (encoding != null && encoding.lowercase(Locale.ROOT).contains("gzip")) {
                GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
            } else {
                data
            }
            if (bytes.isEmpty()) return emptyMap()
            try {
                @Suppress("UNCHECKED_CAST")
                return Json.parse(String(bytes, Charsets.UTF_8)) as? Map<String, Any?>
                    ?: throw SafeSkyNetworkException("$what: the answer is not a JSON object")
            } catch (e: IllegalArgumentException) {
                throw SafeSkyNetworkException("$what: the answer is not JSON (${e.message})", e)
            }
        }

        private fun isCertificateFailure(e: Throwable): Boolean {
            var cause: Throwable? = e
            while (cause != null) {
                if (cause is CertificateException || cause is CertPathValidatorException ||
                    cause is SSLPeerUnverifiedException) return true
                if (cause.cause === cause) break
                cause = cause.cause
            }
            return false
        }

        private fun transportError(what: String, e: IOException): TransportException {
            if (isCertificateFailure(e)) {
                return TransportException("$what: the certificate of the API could not be verified (${e.message}). " +
                    "The trust store of this Java runtime does not hold the authority that signed it: update the " +
                    "Java runtime (old Java 8 builds miss recent root certificates) or, behind a proxy that " +
                    "inspects TLS, import the proxy's certificate in the trust store (keytool -importcert -cacerts). " +
                    "On Android, update the device or declare the authority in a network security configuration.", e)
            }
            return TransportException("$what: $e", e)
        }
    }
}
