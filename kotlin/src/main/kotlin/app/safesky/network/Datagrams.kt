package app.safesky.network

/**
 * The datagram layer on its own, for an app that keeps its own UDP socket (API specification 5.2).
 *
 * [encode] turns a position into the signed datagram the API expects, in the binary (`SSN2`) or text (`SSN1`)
 * layout; [decode] reads one reply datagram. The signing keys are derived once, here, from the API key, which never
 * travels. Send each datagram to [addresses] `.udp` and read the replies on the same socket.
 *
 * What [Client] adds on top, and what an app that keeps its own socket then does itself: one position per second
 * at most per aircraft, the replies gathered when the traffic comes in several datagrams, and the link supervision
 * of the specification 4.8 (rebind the socket after five seconds without a reply, follow the network changes, never
 * switch to HTTPS in the air). Prefer [Client] unless the app already has that layer.
 *
 * ```kotlin
 * val datagrams = Datagrams(apiKey)
 * socket.send(DatagramPacket(datagrams.encode(position), ...))
 * val reply = datagrams.decode(received)   // reply.traffic, reply.refusal
 * ```
 *
 * Thread safe: an instance holds only the derived keys.
 */
class Datagrams @JvmOverloads constructor(apiKey: String, val layout: UdpLayout = UdpLayout.BINARY) {

    /** The key identifier carried in every datagram: never the key itself. */
    val kid: String

    /** The sandbox for a `ssn_test_` key, the production Network for a `ssn_live_` key. */
    val addresses: Addresses

    private val kidBytes: ByteArray
    private val udpKey: ByteArray

    init {
        require(apiKey.startsWith("ssn_test_") || apiKey.startsWith("ssn_live_")) {
            "apiKey: a SafeSky Network API key starts with ssn_test_ or ssn_live_"
        }
        addresses = if (apiKey.startsWith("ssn_test_")) SANDBOX else PRODUCTION
        kid = Signing.deriveKid(apiKey)
        kidBytes = Signing.kidBytes(apiKey)
        udpKey = Signing.deriveKey(apiKey, Signing.INFO_UDP)
    }

    /**
     * The signed datagram for [position], in [layout]. A position without `lastUpdate` is stamped with the current
     * second. Throws [IllegalArgumentException] for a position the library can tell is wrong (the API checks
     * everything again and answers with a refusal).
     */
    fun encode(position: Position): ByteArray {
        val p = position.stamped()
        p.validate()
        return if (layout == UdpLayout.BINARY) Codec.binaryDatagram(kidBytes, udpKey, p)
        else Codec.textDatagram(kid, udpKey, p)
    }

    /**
     * One reply datagram, in either layout. Throws [IllegalArgumentException] for a datagram that is not a reply of
     * the API: ignore it and keep reading.
     */
    fun decode(datagram: ByteArray): DatagramReply {
        val r = Codec.decodeReply(datagram)
        return DatagramReply(r.index, r.total, r.items, r.refusal)
    }
}

/**
 * One reply datagram. The traffic around the position can take several datagrams: this one is part [index] of
 * [total] (both from 1), and the full picture is all [total] parts of the same reply. A [refusal] says why the API
 * did not take the position (`reason` is a stable key you can test in code); [traffic] is then empty. [traffic]
 * holds every item of the datagram, advisories among them ([TrafficItem.isAdvisory]), each with its
 * [TrafficItem.advisory] radius when the reply carries it.
 */
data class DatagramReply(
    val index: Int,
    val total: Int,
    val traffic: List<TrafficItem>,
    val refusal: Refusal?,
)
