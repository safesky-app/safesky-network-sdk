package app.safesky.network

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The shared test vectors (API specification 4.7): every library and the server pass the same file. */
@Suppress("UNCHECKED_CAST")
class VectorsTest {

    private val v: Map<String, Any?> = load()
    private val key = v["key"] as String

    @Test
    fun kidAndKeys() {
        assertEquals(v["kid"], Signing.deriveKid(key))
        assertEquals(v["http_key_hex"], Signing.hex(Signing.deriveKey(key, Signing.INFO_HTTP)))
        assertEquals(v["udp_key_hex"], Signing.hex(Signing.deriveKey(key, Signing.INFO_UDP)))
    }

    @Test
    fun canonicalRequestAndHttpSignature() {
        val canonical = Signing.canonicalRequest(v["method"] as String, v["path"] as String, v["query"] as String,
            v["host"] as String, v["date"] as String, v["nonce"] as String, (v["body"] as String).toByteArray())
        assertEquals(v["canonical_request"], canonical)
        assertEquals(v["http_signature"], Signing.signHttp(Signing.deriveKey(key, Signing.INFO_HTTP), canonical))
        val header = Signing.authorizationHeader(Signing.deriveKid(key), v["http_signature"] as String)
        assertEquals("SS-HMAC Credential=fWboXdH0x-xVeLTmM_AOvw/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, " +
            "Signature=DmaExHQB74K0LTlugwD6198Zm7kVRk6+2QvxPv6YkqE=", header)
    }

    @Test
    fun udpSignature() {
        val signature = Signing.signUdp(Signing.deriveKey(key, Signing.INFO_UDP), (v["body"] as String).toByteArray())
        assertEquals(v["udp_signature"], Base64.encodeUrl(signature))
    }

    @Test
    fun theBodyOfTheVectorsIsWhatTheLibrarySends() {
        val p = Position(id = "OO-ABC", latitude = 50.6943, longitude = 4.3907, altitude = 450.0,
            lastUpdate = 1763200000, groundSpeed = 42.0, course = 270.0, aircraftType = "MOTORPLANE")
        assertEquals(v["body"], Json.write(p.toJson()))
    }

    @Test
    fun queryIsSortedAsRawStrings() {
        assertEquals("a=2&b=1&lat=50", Signing.canonicalQuery("lat=50&b=1&a=2"))
        assertEquals("", Signing.canonicalQuery(""))
        assertEquals("", Signing.canonicalQuery(null))
    }

    @Test
    fun textAndBinaryDatagrams() {
        val datagrams = v["udp_datagrams"] as List<Map<String, Any?>>
        assertEquals(2, datagrams.size)
        val udpKey = Signing.deriveKey(key, Signing.INFO_UDP)
        for (d in datagrams) {
            val name = d["name"] as String
            val p = position(d["position"] as Map<String, Any?>)
            val text = Codec.textPayload(p)
            val binary = Codec.binaryPayload(p)
            assertEquals(d["text_payload"], String(text, Charsets.US_ASCII), name)
            assertEquals(d["text_signature"], Base64.encodeUrl(Signing.signUdp(udpKey, text)), name)
            assertEquals(d["text_datagram"], String(Codec.textDatagram(key, p), Charsets.US_ASCII), name)
            assertEquals(d["binary_payload_hex"], Signing.hex(binary), name)
            assertEquals(d["binary_signature_hex"], Signing.hex(Signing.signUdp(udpKey, binary)), name)
            assertEquals(d["binary_datagram_hex"], Signing.hex(Codec.binaryDatagram(key, p)), name)
        }
    }

    @Test
    fun binaryReplyDecodes() {
        val r = v["binary_reply"] as Map<String, Any?>
        val reply = Codec.decodeReply(unhex(r["hex"] as String))
        assertEquals(r["index"], reply.index.toLong())
        assertEquals(r["total"], reply.total.toLong())
        val expected = (r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
        assertEquals(2, expected.size)
        assertEquals(expected, reply.items)
        assertNull(reply.refusal)
    }

    @Test
    fun binaryReplyEncodesAsTheServer() {
        val r = v["binary_reply"] as Map<String, Any?>
        val items = (r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
        assertEquals(r["hex"], Signing.hex(Codec.encodeBinaryReply(1, 2, items)))
    }

    @Test
    fun advisoryRadiusDecodesInBothLayouts() {
        // An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1):
        // the advisory gets it, and the aircraft after it is read whole.
        for (name in listOf("binary_advisory_reply", "text_advisory_reply")) {
            val r = v[name] as Map<String, Any?>
            val raw = (r["hex"] as String?)?.let { unhex(it) } ?: (r["datagram"] as String).toByteArray()
            val reply = Codec.decodeReply(raw)
            assertNull(reply.refusal, name)
            val expected = (r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
            assertEquals(3, expected.size, name)
            assertEquals(expected, reply.items, name)
            assertTrue(reply.items[1].isAdvisory, name)
            assertEquals(Advisory(radius = 450), reply.items[1].advisory, name)
            assertNull(reply.items[0].advisory, name)
            assertNull(reply.items[2].advisory, name)
            assertEquals("OO-XYZ", reply.items[2].callSign, name)
            assertEquals(700L, reply.items[2].distance, name)
        }
    }

    @Test
    fun advisoryRadiusEncodesAsTheServer() {
        val r = v["binary_advisory_reply"] as Map<String, Any?>
        val items = (r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
        assertEquals(r["hex"], Signing.hex(Codec.encodeBinaryReply((r["index"] as Long).toInt(),
            (r["total"] as Long).toInt(), items)))
    }

    @Test
    fun binaryRefusalDecodesAndEncodes() {
        val r = v["binary_refusal"] as Map<String, Any?>
        val refusal = Codec.decodeReply(unhex(r["hex"] as String)).refusal
        assertNotNull(refusal)
        assertEquals((r["status"] as Long).toInt(), refusal!!.status)
        assertEquals(r["reason"], refusal.reason)
        assertEquals(r["field"], refusal.field)
        assertEquals(r["message"], refusal.message)
        assertEquals(r["hex"], Signing.hex(Codec.encodeBinaryRefusal(refusal)))
    }

    @Test
    fun textReplyAndRefusalDecode() {
        val t = v["text_reply"] as Map<String, Any?>
        val reply = Codec.decodeReply((t["datagram"] as String).toByteArray())
        assertEquals(1, reply.index)
        assertEquals(2, reply.total)
        val expected = (t["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
        assertEquals(2, expected.size)
        assertEquals(expected, reply.items)
        val refusal = Codec.decodeReply(((v["text_refusal"] as Map<String, Any?>)["datagram"] as String).toByteArray())
            .refusal
        assertNotNull(refusal)
        assertEquals("units", refusal!!.reason)
        assertEquals("altitude", refusal.field)
        assertEquals(400, refusal.status) // the text layout carries no status code
    }

    @Test
    fun typeCodesAreFrozen() {
        assertEquals(19, TYPE_CODES.size)
        assertEquals(7, Codec.typeCode("MOTORPLANE"))
        assertEquals(14, Codec.typeCode("THREE_AXES_LIGHT_PLANE"))
        assertEquals(18, Codec.typeCode("SLACKLINE"))
        assertEquals("UNKNOWN", Codec.typeName(200))
        assertEquals(16, SENDABLE_TYPES.size)
    }

    @Test
    fun roundingIsHalfUp() {
        assertEquals(3L, Codec.round(2.5))
        assertEquals(-2L, Codec.round(-2.5))
        assertEquals(-15L, Codec.round(-1.5 * 10))
    }

    @Test
    fun numbersAreWrittenAsPythonWritesThem() {
        assertEquals("50.6943", Json.formatDouble(50.6943))
        assertEquals("-12.4", Json.formatDouble(-12.4))
        assertEquals("50.0", Json.formatDouble(50.0))
        assertEquals("0.0001", Json.formatDouble(0.0001))
        assertEquals("1e-05", Json.formatDouble(0.00001))
        assertEquals("1.5e-07", Json.formatDouble(1.5e-7))
        assertEquals("1e+16", Json.formatDouble(1e16))
        assertEquals("1234567890123456.8", Json.formatDouble(1234567890123456.8))
        assertEquals("0.30000000000000004", Json.formatDouble(0.1 + 0.2))
        assertEquals("[\"\\u00e9\\n\",1,null,true]", Json.write(listOf("é\n", 1, null, true)))
    }

    @Test
    fun jsonReadsWhatItWrites() {
        val value = mapOf("a" to listOf(1L, -2.5, "x\"yé"), "b" to null, "c" to false, "d" to emptyMap<String, Any?>())
        assertEquals(value, Json.parse(Json.write(value)))
        assertEquals(1.0e-5, Json.parse("1E-5"))
        assertEquals(12L, Json.parse(" 12 "))
    }

    @Test
    fun base64() {
        assertEquals("", Base64.encode(ByteArray(0)))
        assertEquals("Zg==", Base64.encode("f".toByteArray()))
        assertEquals("Zm8=", Base64.encode("fo".toByteArray()))
        assertEquals("Zm9vYmFy", Base64.encode("foobar".toByteArray()))
        assertEquals("-_8", Base64.encodeUrl(byteArrayOf(0xfb.toByte(), 0xff.toByte())))
        assertArrayEquals(byteArrayOf(1, 2), unhex("0102"))
    }

    companion object {
        fun load(): Map<String, Any?> {
            val path = System.getProperty("safesky.vectors") ?: "../test-vectors/network-api-vectors.json"
            @Suppress("UNCHECKED_CAST")
            return Json.parse(File(path).readText(Charsets.UTF_8)) as Map<String, Any?>
        }

        fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        private fun num(d: Map<String, Any?>, name: String): Double? = (d[name] as? Number)?.toDouble()

        @Suppress("UNCHECKED_CAST")
        fun position(d: Map<String, Any?>): Position = Position(
            id = d["id"] as String,
            latitude = num(d, "latitude")!!,
            longitude = num(d, "longitude")!!,
            altitude = num(d, "altitude")!!,
            groundSpeed = num(d, "ground_speed")!!,
            course = num(d, "course")!!,
            aircraftType = d["aircraft_type"] as String,
            status = d["status"] as? String ?: AIRBORNE,
            lastUpdate = (d["last_update"] as? Number)?.toLong(),
            verticalRate = num(d, "vertical_rate"),
            callSign = d["call_sign"] as? String,
            rfIds = d["rf_ids"] as? List<String>,
            accuracy = num(d, "accuracy"),
            altitudeAccuracy = num(d, "altitude_accuracy"),
        )
    }
}
