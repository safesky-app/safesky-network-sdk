package app.safesky.network

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** The public datagram layer against the shared test vectors. */
@Suppress("UNCHECKED_CAST")
class DatagramsTest {

    private val v: Map<String, Any?> = VectorsTest.load()
    private val key = v["key"] as String

    @Test
    fun encodeGivesTheVectorDatagramsInBothLayouts() {
        val binary = Datagrams(key)
        val text = Datagrams(key, UdpLayout.TEXT)
        assertEquals(UdpLayout.BINARY, binary.layout)
        assertEquals(v["kid"], binary.kid)
        for (d in v["udp_datagrams"] as List<Map<String, Any?>>) {
            val p = VectorsTest.position(d["position"] as Map<String, Any?>)
            assertEquals(d["binary_datagram_hex"], Signing.hex(binary.encode(p)), d["name"] as String)
            assertEquals(d["text_datagram"], String(text.encode(p), Charsets.US_ASCII), d["name"] as String)
        }
    }

    @Test
    fun decodeReadsTheVectorReplies() {
        val datagrams = Datagrams(key)
        val r = v["binary_reply"] as Map<String, Any?>
        val items = (r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }
        assertEquals(DatagramReply(1, 2, items, null), datagrams.decode(VectorsTest.unhex(r["hex"] as String)))
        val t = v["text_reply"] as Map<String, Any?>
        assertEquals((t["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) },
            datagrams.decode((t["datagram"] as String).toByteArray()).traffic)
        val refusal = datagrams.decode(VectorsTest.unhex((v["binary_refusal"] as Map<String, Any?>)["hex"] as String))
            .refusal!!
        assertEquals("units", refusal.reason)
        assertEquals(422, refusal.status)
        val textRefusal = (v["text_refusal"] as Map<String, Any?>)["datagram"] as String
        assertEquals("altitude", datagrams.decode(textRefusal.toByteArray()).refusal?.field)
    }

    @Test
    fun decodeReadsTheRadiusOfAnAdvisory() {
        val datagrams = Datagrams(key)
        val b = v["binary_advisory_reply"] as Map<String, Any?>
        val t = v["text_advisory_reply"] as Map<String, Any?>
        for ((raw, r) in listOf(VectorsTest.unhex(b["hex"] as String) to b, (t["datagram"] as String).toByteArray() to t)) {
            val reply = datagrams.decode(raw)
            assertEquals((r["items"] as List<Map<String, Any?>>).map { TrafficItem.fromJson(it) }, reply.traffic)
            assertEquals(Advisory(radius = 450), reply.traffic[1].advisory)
            assertEquals("OO-XYZ", reply.traffic[2].callSign)
        }
    }

    @Test
    fun theKeyPicksTheNetwork() {
        assertEquals(SANDBOX, Datagrams("ssn_test_abc").addresses)
        assertEquals(PRODUCTION, Datagrams("ssn_live_abc").addresses)
        assertThrows(IllegalArgumentException::class.java) { Datagrams("abc") }
    }

    @Test
    fun aPositionWithoutTimeIsStampedAndAWrongOneThrows() {
        val datagrams = Datagrams("ssn_test_abc")
        val p = Position(id = "OO-ABC", latitude = 50.69, longitude = 4.39, altitude = 450.0, groundSpeed = 42.0,
            course = 270.0, aircraftType = "MOTORPLANE")
        assertEquals(4 + 16 + 16 + 1 + 1 + 6 + 4 + 4 + 2 + 4 + 2 + 2 + 1 + 1, datagrams.encode(p).size)
        assertThrows(IllegalArgumentException::class.java) { datagrams.encode(p.copy(latitude = 91.0)) }
    }

    @Test
    fun anythingElseIsNotAReply() {
        val datagrams = Datagrams("ssn_test_abc")
        assertThrows(IllegalArgumentException::class.java) { datagrams.decode("HELLO".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { datagrams.decode(ByteArray(0)) }
    }
}
