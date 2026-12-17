package app.safesky.network

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val KEY = "ssn_test_unittest0000000000000000000000000000000000"

private val OTHER = TrafficItem(id = "SN0123456789", latitude = 50.7, longitude = 4.4, altitude = 600,
    lastUpdate = 1763200000, groundSpeed = 30.0, course = 90.0, aircraftType = "GLIDER", status = AIRBORNE,
    distance = 1500)

private val OTHER_JSON: Map<String, Any?> = mapOf("id" to OTHER.id, "latitude" to 50.7, "longitude" to 4.4,
    "altitude" to 600, "last_update" to 1763200000L, "ground_speed" to 30, "course" to 90, "aircraft_type" to "GLIDER",
    "status" to "AIRBORNE", "distance" to 1500)

/** An advisory as a UDP datagram carries it: among the items, told apart by its type, without its area. */
private val ADVISORY = TrafficItem(id = "SA7C1E2B9D40", latitude = 50.843, longitude = 4.355, altitude = 120,
    lastUpdate = 1763200000, groundSpeed = null, course = null, aircraftType = "UAV", status = AIRBORNE,
    callSign = "Bridge survey", transponderType = "ADVISORY", distance = 3100)

private val AREA_JSON: Map<String, Any?> = mapOf("type" to "Polygon", "coordinates" to listOf(listOf(
    listOf(4.35, 50.84), listOf(4.36, 50.84), listOf(4.36, 50.85), listOf(4.35, 50.84))))

/** The same advisory as an HTTPS answer carries it, with its `advisory` object. */
private val ADVISORY_JSON: Map<String, Any?> = mapOf("id" to ADVISORY.id, "latitude" to 50.843, "longitude" to 4.355,
    "altitude" to 120, "last_update" to 1763200000L, "aircraft_type" to "UAV", "status" to "AIRBORNE",
    "call_sign" to "Bridge survey", "transponder_type" to "ADVISORY", "distance" to 3100,
    "advisory" to mapOf("radius" to 450, "remarks" to "Inspection of the bridge, 2 drones", "area" to AREA_JSON))

private fun position(id: String = "unit-1", altitude: Double = 450.0, aircraftType: String = "MOTORPLANE") =
    Position(id = id, latitude = 50.6943, longitude = 4.3907, altitude = altitude, groundSpeed = 42.0, course = 270.0,
        aircraftType = aircraftType)

/** One answer of the HTTP stand in: a status, headers, and a JSON body or a function of the request body. */
private class Answer(val status: Int, val headers: Map<String, String> = emptyMap(), val gzip: Boolean = false,
                     val body: (Any?) -> Any?)

private class Seen(val method: String, val path: String, val query: String, val gzip: Boolean, val json: Any?,
                   val nonce: String, val userAgent: String?)

/** Verifies SS-HMAC like the server, then answers from the scenario of the test. */
private class FakeApi {
    val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val seen: MutableList<Seen> = Collections.synchronizedList(ArrayList())
    private val nonces = Collections.synchronizedSet(HashSet<String>())
    @Volatile var scenario: List<Answer> = emptyList()
    val port get() = server.address.port

    init {
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { handle(it) }
        server.start()
    }

    private fun handle(x: HttpExchange) {
        val body = x.requestBody.use { it.readBytes() }
        val headers = x.requestHeaders
        val uri = x.requestURI
        val query = uri.rawQuery ?: ""
        val nonce = headers.getFirst("X-SS-Nonce") ?: ""
        val canonical = Signing.canonicalRequest(x.requestMethod, uri.rawPath, query, headers.getFirst("Host") ?: "",
            headers.getFirst("X-SS-Date") ?: "", nonce, body)
        val expected = Signing.signHttp(Signing.deriveKey(KEY, Signing.INFO_HTTP), canonical)
        val authorization = headers.getFirst("Authorization") ?: ""
        // Health is public, as on the server: no signature, and the client sends none.
        val public = uri.rawPath == "/v1/network/health" && authorization.isEmpty()
        val ok = public || authorization.contains("Signature=$expected") &&
            authorization.contains("Credential=${Signing.deriveKid(KEY)}/v1") &&
            headers.getFirst("X-SS-Alg") == "SS-HMAC-SHA256-V1" && nonces.add(nonce)
        val gzipped = headers.getFirst("Content-Encoding") == "gzip"
        val decoded = if (gzipped) GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() } else body
        val json = if (decoded.isNotEmpty()) Json.parse(String(decoded, Charsets.UTF_8)) else null
        val index = synchronized(seen) {
            seen.add(Seen(x.requestMethod, uri.rawPath, query, gzipped, json, nonce, headers.getFirst("User-Agent")))
            seen.size - 1
        }
        val answer = if (!ok) {
            Answer(401) { mapOf("reason" to "signature", "field" to null, "message" to "bad signature") }
        } else {
            scenario[minOf(index, scenario.size - 1)]
        }
        var data = Json.write(answer.body(json)).toByteArray(Charsets.UTF_8)
        for ((name, value) in answer.headers) x.responseHeaders.add(name, value)
        x.responseHeaders.add("Content-Type", "application/json")
        if (answer.gzip) {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            data = out.toByteArray()
            x.responseHeaders.add("Content-Encoding", "gzip")
        }
        x.sendResponseHeaders(answer.status, data.size.toLong())
        x.responseBody.use { it.write(data) }
    }

    fun stop() {
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }
}

/** Verifies the UDP signature and replies with two datagrams, as the API cuts long replies. */
private class FakeUdp : Thread() {
    val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
    val port get() = socket.localPort
    val received: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
    @Volatile var mode = "reply"

    init { isDaemon = true }

    override fun run() {
        val udpKey = Signing.deriveKey(KEY, Signing.INFO_UDP)
        val buffer = ByteArray(65535)
        while (true) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: Exception) {
                return
            }
            val data = buffer.copyOf(packet.length)
            received.add(data)
            val address = packet.socketAddress
            if (mode == "silent") continue
            if (String(data, 0, 4, Charsets.US_ASCII) == "SSN2") {
                val signature = data.copyOfRange(20, 36)
                val payload = data.copyOfRange(36, data.size)
                if (!Signing.signUdp(udpKey, payload).contentEquals(signature)) continue
                if (!data.copyOfRange(4, 20).contentEquals(Signing.kidBytes(KEY))) continue
                if (mode == "refuse") {
                    send(Codec.encodeBinaryRefusal(Refusal(422, "units", "altitude", "metres")), address)
                    continue
                }
                if (mode == "advisory") {
                    // An advisory among the aircraft, as the datagrams carry it.
                    send(Codec.encodeBinaryReply(1, 1, listOf(OTHER, ADVISORY, OTHER.copy(id = "SECOND"))), address)
                    continue
                }
                // Part 2 first: the client puts the parts back in order.
                send("not a reply".toByteArray(), address)
                send(Codec.encodeBinaryReply(2, 2, listOf(OTHER.copy(id = "SECOND"))), address)
                send(Codec.encodeBinaryReply(1, 2, listOf(OTHER)), address)
            } else {
                var newline = data.indexOf('\n'.code.toByte())
                val head = String(data, 0, newline, Charsets.US_ASCII).split(" ")
                val payload = data.copyOfRange(newline + 1, data.size)
                if (head[1] != Signing.deriveKid(KEY)) continue
                if (Base64.encodeUrl(Signing.signUdp(udpKey, payload)) != head[2]) continue
                if (mode == "refuse") {
                    send(("SSN1 ERR\n" + Json.write(mapOf("reason" to "units", "field" to "altitude",
                        "message" to "metres"))).toByteArray(), address)
                    continue
                }
                val row = listOf(OTHER.id, OTHER.latitude, OTHER.longitude, OTHER.altitude, OTHER.lastUpdate, 30, 90,
                    1, "A", null, null, null, 1500)
                val rows = if (mode == "advisory") listOf(row, listOf(ADVISORY.id, ADVISORY.latitude, ADVISORY.longitude,
                    ADVISORY.altitude, ADVISORY.lastUpdate, null, null, 5, "A", null, ADVISORY.callSign, "ADVISORY", 3100))
                else listOf(row)
                send(("SSN1 OK 1/1\n" + Json.write(rows)).toByteArray(), address)
            }
        }
    }

    private fun send(data: ByteArray, address: java.net.SocketAddress) =
        socket.send(DatagramPacket(data, data.size, address))
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClientTest {
    private lateinit var api: FakeApi
    private lateinit var udp: FakeUdp
    private lateinit var baseUrl: String
    private lateinit var client: Client

    @BeforeAll
    fun start() {
        api = FakeApi()
        baseUrl = "http://127.0.0.1:${api.port}"
        udp = FakeUdp()
        udp.start()
    }

    @AfterAll
    fun stop() {
        api.stop()
        udp.socket.close()
    }

    @BeforeEach
    fun setUp() {
        api.seen.clear()
        api.scenario = listOf(Answer(200) { mapOf("accepted" to true, "traffic" to listOf(OTHER_JSON)) })
        udp.mode = "reply"
        udp.received.clear()
        client = Client(KEY, baseUrl = baseUrl, udpAddress = UdpAddress("127.0.0.1", udp.port),
            udpReplyTimeout = 0.5, minInterval = 0.2)
    }

    @AfterEach
    fun tearDown() = client.close()

    @Test
    fun keyPrefixPicksTheAddresses() {
        assertEquals("https://sandbox-api.safesky-network.com", Client(KEY).baseUrl)
        assertEquals(UdpAddress("sandbox-udp.safesky-network.com", 52100), Client(KEY).udpAddress)
        assertEquals("https://api.safesky-network.com", Client("ssn_live_x").baseUrl)
        assertEquals(UdpAddress("udp.safesky-network.com", 52100), Client("ssn_live_x").udpAddress)
        assertThrows(IllegalArgumentException::class.java) { Client("sk_live_enterprise") }
        assertThrows(IllegalArgumentException::class.java) { Client("") }
    }

    @Test
    fun httpsPositionIsSignedAndReturnsTraffic() {
        val result = client.sendPosition(position(), transport = Transport.HTTPS, radius = 5000)
        assertEquals(true, result.accepted)
        assertEquals(Transport.HTTPS, result.transport)
        assertEquals(OTHER, result.traffic[0])
        val seen = api.seen[0]
        assertEquals("POST", seen.method)
        assertEquals("/v1/positions", seen.path)
        assertEquals("radius=5000", seen.query)
        assertFalse(seen.gzip)
        assertEquals("safesky-network-kotlin/0.3.0", seen.userAgent)
        val body = seen.json as Map<*, *>
        assertEquals("MOTORPLANE", body["aircraft_type"])
        assertEquals(450L, body["altitude"])
        assertTrue(body["last_update"] is Long)
    }

    @Test
    fun httpsAdvisoriesComeApartWithTheirArea() {
        api.scenario = listOf(Answer(200) {
            mapOf("accepted" to true, "traffic" to listOf(OTHER_JSON), "advisories" to listOf(ADVISORY_JSON))
        })
        val result = client.sendPosition(position(), transport = Transport.HTTPS)
        assertEquals(true, result.accepted)
        assertEquals(listOf(OTHER), result.traffic)
        assertNull(result.traffic[0].advisory)
        assertEquals(1, result.advisories.size)
        val advisory = result.advisories[0]
        assertTrue(advisory.isAdvisory)
        assertEquals(ADVISORY.id, advisory.id)
        assertEquals("UAV", advisory.aircraftType)
        assertEquals(3100L, advisory.distance)
        assertEquals(450, advisory.advisory?.radius)
        assertEquals("Inspection of the bridge, 2 drones", advisory.advisory?.remarks)
        assertEquals(AREA_JSON, advisory.advisory?.area)
        assertEquals(ADVISORY, advisory.copy(advisory = null))

        api.scenario = listOf(Answer(200) {
            mapOf("traffic" to listOf(OTHER_JSON), "advisories" to listOf(ADVISORY_JSON), "limits" to mapOf("radius" to 20000))
        })
        val around = client.getTraffic(50.7, 4.4)
        assertEquals(listOf(OTHER), around.traffic)
        assertEquals(listOf(ADVISORY.id), around.advisories.map { it.id })
        assertEquals("Polygon", around.advisories[0].advisory?.area?.get("type"))
        assertEquals(20000L, around.limits["radius"])
    }

    @Test
    fun anOlderServerMixesAdvisoriesIntoTheTrafficAndTheClientSplitsThem() {
        api.scenario = listOf(Answer(200) {
            mapOf("accepted" to true, "traffic" to listOf(OTHER_JSON, ADVISORY_JSON, OTHER_JSON + ("id" to "SECOND")))
        })
        val result = client.sendPosition(position(), transport = Transport.HTTPS)
        assertEquals(listOf(OTHER.id, "SECOND"), result.traffic.map { it.id })
        assertTrue(result.traffic.none { it.isAdvisory })
        assertEquals(listOf(ADVISORY.id), result.advisories.map { it.id })
        assertEquals(450, result.advisories[0].advisory?.radius)

        api.scenario = listOf(Answer(200) {
            mapOf("traffic" to listOf(ADVISORY_JSON, OTHER_JSON), "limits" to emptyMap<String, Any>())
        })
        val around = client.getTrafficInBox(50.6, 4.3, 50.9, 4.6)
        assertEquals(listOf(OTHER), around.traffic)
        assertEquals(listOf(ADVISORY.id), around.advisories.map { it.id })
        assertEquals(emptyList<TrafficItem>(), client.getTrafficInBox(50.6, 4.3, 50.9, 4.6).traffic.filter { it.isAdvisory })
    }

    @Test
    fun aRefusalThrowsWithItsReasonAndIsNotRetried() {
        api.scenario = listOf(Answer(422) { mapOf("reason" to "units", "field" to "altitude", "message" to "metres AMSL") })
        val e = assertThrows(RefusedException::class.java) {
            client.sendPosition(position(), transport = Transport.HTTPS)
        }
        assertEquals("units", e.reason)
        assertEquals(422, e.status)
        assertEquals("altitude", e.field)
        assertEquals("metres AMSL", e.refusal.message)
        assertEquals(1, api.seen.size)
    }

    @Test
    fun answer429WaitsAsAskedThenSucceedsWithANewNonce() {
        api.scenario = listOf(
            Answer(429, mapOf("Retry-After" to "1")) { mapOf("reason" to "rate", "field" to null, "message" to "slow down") },
            Answer(200) { mapOf("traffic" to emptyList<Any>(), "limits" to mapOf("max_radius" to 50000)) },
        )
        val started = System.nanoTime()
        val result = client.getTraffic(50.69, 4.39, 3000)
        assertTrue((System.nanoTime() - started) / 1e9 >= 1.0)
        assertEquals(2, api.seen.size)
        assertTrue(api.seen[0].nonce != api.seen[1].nonce)
        assertEquals("lat=50.69&lng=4.39&radius=3000", api.seen[0].query)
        assertEquals(50000L, result.limits["max_radius"])
    }

    @Test
    fun answer429ThatPersistsThrowsRateLimited() {
        api.scenario = listOf(Answer(429, mapOf("Retry-After" to "0")) {
            mapOf("reason" to "rate", "field" to null, "message" to "slow down")
        })
        val e = assertThrows(RateLimitedException::class.java) { client.getTraffic(50.69, 4.39) }
        assertEquals(0.0, e.retryAfter)
        assertEquals("rate", e.reason)
        assertEquals(client.maxRetries + 1, api.seen.size)
    }

    @Test
    fun answer503IsRetriedThenSucceeds() {
        api.scenario = listOf(
            Answer(503) { mapOf("reason" to "unavailable") },
            Answer(200, gzip = true) { mapOf("traffic" to listOf(OTHER_JSON), "limits" to emptyMap<String, Any>()) },
        )
        val result = client.getTraffic(50.69, 4.39)
        assertEquals(listOf(OTHER), result.traffic) // the gzipped answer is decompressed
        assertEquals(2, api.seen.size)
    }

    @Test
    fun answer503ThatPersistsThrowsTransport() {
        val quick = Client(KEY, baseUrl = baseUrl, maxRetries = 1)
        api.scenario = listOf(Answer(503) { mapOf("reason" to "unavailable") })
        assertThrows(TransportException::class.java) { quick.getTraffic(50.69, 4.39) }
        assertEquals(2, api.seen.size)
    }

    @Test
    fun noServerIsATransportErrorAfterTheRetries() {
        val port = ServerSocket(0).use { it.localPort }
        val quick = Client(KEY, baseUrl = "http://127.0.0.1:$port", maxRetries = 1, timeout = 1.0)
        assertThrows(TransportException::class.java) { quick.health() }
        assertThrows(TransportException::class.java) { quick.getTraffic(50.69, 4.39) }
    }

    @Test
    fun boxQuery() {
        api.scenario = listOf(Answer(200) { mapOf("traffic" to emptyList<Any>(), "limits" to emptyMap<String, Any>()) })
        client.getTrafficInBox(50.6, 4.3, 50.9, 4.6)
        assertEquals("bbox=4.3,50.6,4.6,50.9", api.seen[0].query)
        assertEquals("GET", api.seen[0].method)
        assertEquals("/v1/traffic", api.seen[0].path)
    }

    @Test
    fun ownIdsStayOutOfATrafficQuery() {
        val empty = Answer(200) { mapOf("traffic" to emptyList<Any>(), "limits" to emptyMap<String, Any>()) }
        api.scenario = listOf(empty, empty)
        client.getTraffic(50.69, 4.39, 3000, ids = listOf("OO-ABC"))
        assertEquals("lat=50.69&lng=4.39&radius=3000&id=OO-ABC", api.seen[0].query)
        client.getTrafficInBox(50.6, 4.3, 50.9, 4.6, ids = listOf("OO-ABC", "OO-DEF"))
        assertEquals("bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF", api.seen[1].query)
        assertThrows(IllegalArgumentException::class.java) {
            client.getTraffic(50.69, 4.39, ids = (0 until 51).map { "A$it" })
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.getTraffic(50.69, 4.39, ids = listOf("has,comma"))
        }
        assertEquals(2, api.seen.size)
    }

    @Test
    fun health() {
        api.scenario = listOf(Answer(200) { mapOf("ok" to true, "backend" to "sandbox") })
        assertEquals(true, client.health()["ok"])
    }

    @Test
    fun largeBatchIsGzippedAndSplitBy500() {
        api.scenario = listOf(Answer(200) { body ->
            val list = body as List<*>
            mapOf("accepted" to true, "accepted_count" to list.size - 1, "refused" to listOf(mapOf("index" to 0,
                "id" to (list[0] as Map<*, *>)["id"], "reason" to "cadence", "field" to null, "message" to "")))
        })
        val result = client.sendPositions((0 until 620).map { position("fleet-$it") })
        assertEquals(listOf(500, 120), api.seen.map { (it.json as List<*>).size })
        assertTrue(api.seen.all { it.gzip })
        assertEquals(618, result.acceptedCount)
        assertEquals(listOf(0, 500), result.refused.map { it.index })
        assertEquals(listOf("fleet-0", "fleet-500"), result.refused.map { it.id })
        assertEquals("cadence", result.refused[0].reason)
    }

    @Test
    fun udpBinaryCollectsEveryReplyDatagram() {
        val result = client.sendPosition(position())
        assertEquals(true, result.accepted)
        assertEquals(Transport.UDP, result.transport)
        assertEquals(listOf("SN0123456789", "SECOND"), result.traffic.map { it.id })
        assertEquals("SSN2", String(udp.received[0], 0, 4, Charsets.US_ASCII))
        assertEquals(1500L, result.traffic[0].distance)
        assertEquals("GLIDER", result.traffic[0].aircraftType)
    }

    @Test
    fun udpAdvisoriesAreSplitFromTheItemsOfTheReply() {
        udp.mode = "advisory"
        val result = client.sendPosition(position("adv-1"))
        assertEquals(true, result.accepted)
        assertEquals(listOf(OTHER.id, "SECOND"), result.traffic.map { it.id })
        val advisory = result.advisories.single()
        assertEquals(ADVISORY.id, advisory.id)
        assertEquals("ADVISORY", advisory.transponderType)
        assertEquals("UAV", advisory.aircraftType)
        assertEquals(ADVISORY.callSign, advisory.callSign)
        assertEquals(3100L, advisory.distance)
        assertEquals(120, advisory.altitude)
        assertNull(advisory.advisory) // the datagram does not carry the area
        // A position sent too soon replays the last traffic and the last advisories.
        val again = client.sendPosition(position("adv-1"))
        assertTrue(again.skipped)
        assertEquals(result.traffic, again.traffic)
        assertEquals(result.advisories, again.advisories)

        val text = Client(KEY, udpLayout = UdpLayout.TEXT, udpAddress = UdpAddress("127.0.0.1", udp.port),
            udpReplyTimeout = 0.5)
        val textResult = text.use { it.sendPosition(position("adv-2")) }
        assertEquals(listOf(OTHER.id), textResult.traffic.map { it.id })
        assertEquals(listOf(ADVISORY.id), textResult.advisories.map { it.id })
        assertEquals("UAV", textResult.advisories[0].aircraftType)
        assertEquals("ADVISORY", textResult.advisories[0].transponderType)
    }

    @Test
    fun udpTextLayout() {
        val text = Client(KEY, udpLayout = UdpLayout.TEXT, udpAddress = UdpAddress("127.0.0.1", udp.port),
            udpReplyTimeout = 0.5)
        val result = text.use { it.sendPosition(position("text-1")) }
        assertEquals(true, result.accepted)
        assertEquals("GLIDER", result.traffic[0].aircraftType)
        assertEquals(1500L, result.traffic[0].distance)
        assertTrue(String(udp.received[0], Charsets.US_ASCII).startsWith("SSN1 "))
    }

    @Test
    fun udpSilenceIsNotAnError() {
        udp.mode = "silent"
        val result = client.sendPosition(position("quiet-1"))
        assertNull(result.accepted)
        assertEquals(emptyList<TrafficItem>(), result.traffic)
    }

    @Test
    fun udpRefusalThrows() {
        udp.mode = "refuse"
        val e = assertThrows(RefusedException::class.java) { client.sendPosition(position("refused-1")) }
        assertEquals("units", e.reason)
        assertEquals(422, e.status)
        val text = Client(KEY, udpLayout = UdpLayout.TEXT, udpAddress = UdpAddress("127.0.0.1", udp.port),
            udpReplyTimeout = 0.5)
        val t = assertThrows(RefusedException::class.java) { text.use { it.sendPosition(position("refused-2")) } }
        assertEquals("units", t.reason)
        assertEquals(400, t.status)
    }

    @Test
    fun positionsFasterThanTheCadenceAreNotSent() {
        val first = client.sendPosition(position("fast-1"))
        val second = client.sendPosition(position("fast-1"))
        assertFalse(first.skipped)
        assertTrue(second.skipped)
        assertNull(second.accepted)
        assertEquals(first.traffic, second.traffic)
        assertEquals(1, udp.received.size)
        Thread.sleep(1050) // last_update must move on by a second as well
        assertFalse(client.sendPosition(position("fast-1")).skipped)
        assertEquals(2, udp.received.size)
    }

    @Test
    fun typesTheApiRefusesAreCaughtBeforeSending() {
        position(id = "drone-1", aircraftType = "UAV").validate() // a drone sends its position like any other aircraft
        for (kind in listOf("MILITARY", "STATIC_OBJECT", "SLACKLINE")) {
            assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position(aircraftType = kind)) }
        }
        assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position(id = "with space")) }
        assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position(id = "")) }
        assertThrows(IllegalArgumentException::class.java) {
            client.sendPosition(position().copy(rfIds = listOf("a", "b", "c", "d")))
        }
        assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position().copy(latitude = 91.0)) }
        assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position().copy(status = "FLYING")) }
        assertThrows(IllegalArgumentException::class.java) { client.sendPosition(position().copy(callSign = "Café")) }
        assertEquals(0, udp.received.size)
        assertEquals(0, api.seen.size)
    }
}
