package app.safesky.network

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The two UDP layouts (API specification 5.2).
 *
 * Text, `SSN1`: one ASCII header line `SSN1 <kid> <signature>`, then the position as a positional JSON array.
 * Binary, `SSN2`: `"SSN2" | kid (16 bytes) | signature (16 bytes) | payload`, big endian, one byte lengths.
 * The reference implementation is `BinaryUdpCodec` and `TextUdpCodec` in the `safesky-network-api` module;
 * the shared test vectors (`sdk/test-vectors`) keep the two in agreement.
 */
internal object Codec {
    val TEXT_PREFIX = "SSN1".toByteArray(Charsets.US_ASCII)
    val BINARY_PREFIX = "SSN2".toByteArray(Charsets.US_ASCII)
    const val REPLY_TRAFFIC = 0x01
    const val REPLY_REFUSAL = 0x02

    const val FLAG_CALL_SIGN = 0x01
    const val FLAG_VERTICAL_RATE = 0x02
    const val FLAG_ACCURACY = 0x04
    const val FLAG_ALTITUDE_ACCURACY = 0x08
    const val REPLY_FLAG_DISTANCE = 0x04
    const val REPLY_FLAG_TRANSPONDER = 0x08
    const val REPLY_FLAG_ADVISORY_RADIUS = 0x10
    const val RF_IDS_SHIFT = 4

    /** Rounds half up, as Java's Math.round does. */
    fun round(x: Double): Long = Math.floor(x + 0.5).toLong()

    fun typeCode(aircraftType: String): Int {
        val code = TYPE_CODES.indexOf(aircraftType)
        require(code >= 0) { "aircraftType: unknown type $aircraftType" }
        return code
    }

    fun typeName(code: Int): String = if (code in TYPE_CODES.indices) TYPE_CODES[code] else "UNKNOWN"

    // ------------------------------------------------------------ positions

    fun textPayload(p: Position): ByteArray {
        val row = mutableListOf<Any?>(
            p.id, Json.integral(p.latitude), Json.integral(p.longitude), Json.integral(p.altitude),
            p.lastUpdate, Json.integral(p.groundSpeed), Json.integral(p.course), typeCode(p.aircraftType),
            if (p.status == GROUNDED) "G" else "A", Json.integral(p.verticalRate), p.callSign, p.rfIds,
        )
        // Trailing optional elements may be left out (elements 9 to 11).
        while (row.size > 9 && row[row.size - 1] == null) row.removeAt(row.size - 1)
        return Json.write(row).toByteArray(Charsets.US_ASCII)
    }

    fun binaryPayload(p: Position): ByteArray {
        val ident = ascii(p.id)
        val callSign = p.callSign?.let { ascii(it) }
        val rfIds = (p.rfIds ?: emptyList()).take(3)
        val flags = (if (callSign != null) FLAG_CALL_SIGN else 0) or
            (if (p.verticalRate != null) FLAG_VERTICAL_RATE else 0) or
            (if (p.accuracy != null) FLAG_ACCURACY else 0) or
            (if (p.altitudeAccuracy != null) FLAG_ALTITUDE_ACCURACY else 0) or
            (rfIds.size shl RF_IDS_SHIFT)
        val lastUpdate = p.lastUpdate ?: throw IllegalArgumentException("lastUpdate: stamp the position first")
        val out = Writer()
        out.byte(flags)
        out.string(ident, "id")
        out.int(fits("latitude", round(p.latitude * 1e7), Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()))
        out.int(fits("longitude", round(p.longitude * 1e7), Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()))
        out.short(fits("altitude", round(p.altitude), -32768, 32767))
        out.int(lastUpdate and 0xFFFFFFFFL)
        out.short(fits("groundSpeed", round(p.groundSpeed * 10), 0, 65535))
        out.short(fits("course", round(p.course * 10), 0, 65535))
        out.byte(typeCode(p.aircraftType))
        out.byte(if (p.status == GROUNDED) 0 else 1)
        p.verticalRate?.let { out.short(fits("verticalRate", round(it * 10), -32768, 32767)) }
        p.accuracy?.let { out.short(fits("accuracy", round(it), 0, 65535)) }
        p.altitudeAccuracy?.let { out.short(fits("altitudeAccuracy", round(it), 0, 65535)) }
        callSign?.let { out.string(it, "callSign") }
        for (rf in rfIds) out.string(ascii(rf), "rfIds")
        return out.bytes()
    }

    fun textDatagram(apiKey: String, p: Position): ByteArray =
        textDatagram(Signing.deriveKid(apiKey), Signing.deriveKey(apiKey, Signing.INFO_UDP), p)

    fun textDatagram(kid: String, udpKey: ByteArray, p: Position): ByteArray {
        val payload = textPayload(p)
        val signature = Signing.signUdp(udpKey, payload)
        val header = "SSN1 $kid ${Base64.encodeUrl(signature)}\n".toByteArray(Charsets.US_ASCII)
        return header + payload
    }

    fun binaryDatagram(apiKey: String, p: Position): ByteArray =
        binaryDatagram(Signing.kidBytes(apiKey), Signing.deriveKey(apiKey, Signing.INFO_UDP), p)

    fun binaryDatagram(kidBytes: ByteArray, udpKey: ByteArray, p: Position): ByteArray {
        val payload = binaryPayload(p)
        return BINARY_PREFIX + kidBytes + Signing.signUdp(udpKey, payload) + payload
    }

    // ------------------------------------------------------------ replies

    /** One reply datagram: part [index] of [total] with its aircraft, or a refusal. */
    class Reply(
        val index: Int = 1,
        val total: Int = 1,
        val items: List<TrafficItem> = emptyList(),
        val refusal: Refusal? = null,
    )

    private fun cell(row: List<Any?>, i: Int): Any? = if (i < row.size) row[i] else null

    private fun itemFromRow(row: List<Any?>): TrafficItem = TrafficItem(
        id = cell(row, 0) as String,
        latitude = (cell(row, 1) as Number).toDouble(),
        longitude = (cell(row, 2) as Number).toDouble(),
        altitude = (cell(row, 3) as? Number)?.toInt(),
        lastUpdate = (cell(row, 4) as? Number)?.toLong() ?: 0L,
        groundSpeed = (cell(row, 5) as? Number)?.toDouble(),
        course = (cell(row, 6) as? Number)?.toDouble(),
        aircraftType = typeName((cell(row, 7) as? Number)?.toInt() ?: 0),
        status = if (cell(row, 8) == "G") GROUNDED else AIRBORNE,
        verticalRate = (cell(row, 9) as? Number)?.toDouble(),
        callSign = cell(row, 10) as? String,
        transponderType = cell(row, 11) as? String,
        distance = (cell(row, 12) as? Number)?.toLong(),
        // A fourteenth element is an advisory's radius in metres (specification 4.9, 5.2).
        advisory = (cell(row, 13) as? Number)?.let { Advisory(radius = it.toInt()) },
    )

    fun decodeTextReply(data: ByteArray): Reply {
        var newline = data.indexOf('\n'.code.toByte())
        if (newline < 0) newline = data.size
        val head = String(data, 0, newline, Charsets.US_ASCII)
        val body = if (newline < data.size) String(data, newline + 1, data.size - newline - 1, Charsets.UTF_8) else ""
        val parts = head.trim().split(Regex("\\s+"))
        if (parts.size >= 2 && parts[1] == "ERR") {
            @Suppress("UNCHECKED_CAST")
            val d = Json.parse(body) as Map<String, Any?>
            // The text layout carries no status code: a refusal is a 400.
            return Reply(refusal = Refusal(
                status = (d["status"] as? Number)?.toInt() ?: 400,
                reason = d["reason"] as? String ?: "",
                field = d["field"] as? String,
                message = d["message"] as? String ?: "",
            ))
        }
        require(parts.size >= 3 && parts[1] == "OK") { "not a text reply" }
        val counts = parts[2].split("/")
        require(counts.size == 2) { "not a text reply" }
        val rows = if (body.isNotBlank()) Json.parse(body) as List<*> else emptyList<Any?>()
        return Reply(index = counts[0].toInt(), total = counts[1].toInt(),
            items = rows.map { itemFromRow(it as List<Any?>) })
    }

    fun decodeBinaryReply(data: ByteArray): Reply {
        require(startsWith(data, BINARY_PREFIX)) { "not a binary reply" }
        val b = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        b.position(4)
        val kind = b.get().toInt() and 0xff
        if (kind == REPLY_REFUSAL) {
            val status = b.short.toInt() and 0xffff
            val reason = string(b)
            val field = string(b)
            val length = b.short.toInt() and 0xffff
            val raw = ByteArray(minOf(length, b.remaining()))
            b.get(raw)
            return Reply(refusal = Refusal(status, reason, field.ifEmpty { null }, String(raw, Charsets.UTF_8)))
        }
        require(kind == REPLY_TRAFFIC) { "unknown binary reply type $kind" }
        val index = b.get().toInt() and 0xff
        val total = b.get().toInt() and 0xff
        val count = b.get().toInt() and 0xff
        val items = ArrayList<TrafficItem>(count)
        repeat(count) {
            val ident = string(b)
            val lat = b.int
            val lng = b.int
            val alt = b.short.toInt()
            val ts = b.int.toLong() and 0xFFFFFFFFL
            val gs = b.short.toInt() and 0xffff
            val course = b.short.toInt() and 0xffff
            val code = b.get().toInt() and 0xff
            val status = b.get().toInt() and 0xff
            val flags = b.get().toInt() and 0xff
            val verticalRate = if (flags and FLAG_VERTICAL_RATE != 0) b.short / 10.0 else null
            val distance = if (flags and REPLY_FLAG_DISTANCE != 0) b.int.toLong() and 0xFFFFFFFFL else null
            val callSign = if (flags and FLAG_CALL_SIGN != 0) string(b) else null
            val transponder = if (flags and REPLY_FLAG_TRANSPONDER != 0) string(b) else null
            // An advisory's radius in metres (specification 4.9, 5.2), after the transponder type: a reader that
            // skipped it would misread every item after the advisory.
            val advisory = if (flags and REPLY_FLAG_ADVISORY_RADIUS != 0)
                Advisory(radius = b.short.toInt() and 0xffff) else null
            items.add(TrafficItem(
                id = ident, latitude = lat / 1e7, longitude = lng / 1e7, altitude = alt, lastUpdate = ts,
                groundSpeed = gs / 10.0, course = course / 10.0, aircraftType = typeName(code),
                status = if (status == 0) GROUNDED else AIRBORNE, verticalRate = verticalRate,
                callSign = callSign, transponderType = transponder, distance = distance, advisory = advisory,
            ))
        }
        return Reply(index = index, total = total, items = items)
    }

    /** Decodes a reply in either layout. Throws [IllegalArgumentException] for anything that is not a reply. */
    fun decodeReply(data: ByteArray): Reply {
        try {
            if (startsWith(data, BINARY_PREFIX)) return decodeBinaryReply(data)
            if (startsWith(data, TEXT_PREFIX)) return decodeTextReply(data)
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: RuntimeException) {
            // A truncated datagram, a wrong type in a row: not a reply this library can read.
            throw IllegalArgumentException("not a SafeSky Network API reply: $e", e)
        }
        throw IllegalArgumentException("not a SafeSky Network API reply")
    }

    // ------------------------------------------------------------ reply encoding, for tests and vectors

    /**
     * Mirrors `BinaryUdpCodec.encodeReply` (the server): integer speeds, course and vertical rate, and the radius
     * of an advisory that has one (flag 0x10, capped at 65535 metres).
     */
    fun encodeBinaryReply(index: Int, total: Int, items: List<TrafficItem>): ByteArray {
        val out = Writer()
        out.raw(BINARY_PREFIX)
        out.byte(REPLY_TRAFFIC)
        out.byte(index)
        out.byte(total)
        out.byte(items.size)
        for (t in items) {
            val ident = ascii(t.id).truncated(20)
            val callSign = t.callSign?.let { ascii(it).truncated(16) }
            val transponder = t.transponderType?.let { ascii(it).truncated(12) }
            val radius = if (t.isAdvisory) t.advisory?.radius else null
            val flags = (if (callSign != null) FLAG_CALL_SIGN else 0) or
                (if (t.verticalRate != null) FLAG_VERTICAL_RATE else 0) or
                (if (t.distance != null) REPLY_FLAG_DISTANCE else 0) or
                (if (transponder != null) REPLY_FLAG_TRANSPONDER else 0) or
                (if (radius != null) REPLY_FLAG_ADVISORY_RADIUS else 0)
            out.string(ident, "id")
            out.int(round(t.latitude * 1e7))
            out.int(round(t.longitude * 1e7))
            out.short((t.altitude ?: 0).toLong())
            out.int(t.lastUpdate and 0xFFFFFFFFL)
            out.short(((t.groundSpeed ?: 0.0).toInt() * 10).toLong())
            out.short(((t.course ?: 0.0).toInt() * 10).toLong())
            out.byte(typeCode(t.aircraftType))
            out.byte(if (t.status == GROUNDED) 0 else 1)
            out.byte(flags)
            t.verticalRate?.let { out.short((it.toInt() * 10).toLong()) }
            t.distance?.let { out.int(it) }
            callSign?.let { out.string(it, "callSign") }
            transponder?.let { out.string(it, "transponderType") }
            radius?.let { out.short(it.coerceIn(0, 0xFFFF).toLong()) }
        }
        return out.bytes()
    }

    fun encodeBinaryRefusal(r: Refusal): ByteArray {
        val message = r.message.toByteArray(Charsets.UTF_8).truncated(300)
        val out = Writer()
        out.raw(BINARY_PREFIX)
        out.byte(REPLY_REFUSAL)
        out.short(r.status.toLong())
        out.string(ascii(r.reason), "reason")
        out.string(ascii(r.field ?: ""), "field")
        out.short(message.size.toLong())
        out.raw(message)
        return out.bytes()
    }

    // ------------------------------------------------------------ helpers

    private fun ascii(s: String): ByteArray {
        require(s.all { it.code < 0x80 }) { "ASCII characters only: $s" }
        return s.toByteArray(Charsets.US_ASCII)
    }

    private fun ByteArray.truncated(n: Int): ByteArray = if (size <= n) this else copyOf(n)

    private fun fits(name: String, value: Long, min: Long, max: Long): Long {
        require(value in min..max) { "$name: out of the range the binary layout can carry" }
        return value
    }

    private fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    private fun string(b: ByteBuffer): String {
        val n = b.get().toInt() and 0xff
        val raw = ByteArray(n)
        b.get(raw)
        return String(raw, Charsets.US_ASCII)
    }

    private class Writer {
        private val out = ByteArrayOutputStream()
        fun raw(bytes: ByteArray) = out.write(bytes)
        fun byte(v: Int) = out.write(v and 0xff)
        fun short(v: Long) {
            out.write(((v shr 8) and 0xff).toInt())
            out.write((v and 0xff).toInt())
        }
        fun int(v: Long) {
            out.write(((v shr 24) and 0xff).toInt())
            out.write(((v shr 16) and 0xff).toInt())
            out.write(((v shr 8) and 0xff).toInt())
            out.write((v and 0xff).toInt())
        }
        fun string(bytes: ByteArray, name: String) {
            require(bytes.size <= 255) { "$name: at most 255 characters" }
            out.write(bytes.size)
            out.write(bytes)
        }
        fun bytes(): ByteArray = out.toByteArray()
    }
}
