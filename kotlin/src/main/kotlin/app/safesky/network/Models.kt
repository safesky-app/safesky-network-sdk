@file:JvmName("SafeSkyNetwork")

package app.safesky.network

/** The version of this library. */
const val VERSION = "0.3.0"

const val AIRBORNE = "AIRBORNE"
const val GROUNDED = "GROUNDED"

/**
 * Aircraft types a client may send (specification 4.4): every type but `MILITARY`, `STATIC_OBJECT` and `SLACKLINE`.
 * A drone sends its position with `UAV` like any other aircraft.
 */
@JvmField
val SENDABLE_TYPES: List<String> = listOf(
    "UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
    "AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV",
)

/** The frozen type codes of the UDP layouts (specification 5.2): the index is the code. A code never changes meaning. */
@JvmField
val TYPE_CODES: List<String> = listOf(
    "UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
    "AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV", "MILITARY",
    "STATIC_OBJECT", "SLACKLINE",
)

/** How [Client.sendPosition] sends: UDP for devices in the air, HTTPS for servers. */
enum class Transport { UDP, HTTPS }

/** The two UDP layouts: binary (`SSN2`, the smallest datagram) and text (`SSN1`, readable, for debugging). */
enum class UdpLayout { BINARY, TEXT }

/** A UDP address. */
data class UdpAddress(val host: String, val port: Int)

/** The HTTPS and UDP addresses of one Network. */
data class Addresses(val baseUrl: String, val udp: UdpAddress)

/** Addresses per kind of key (specification 8.2 and 8.3). The prefix of the key picks one. */
@JvmField
val SANDBOX = Addresses("https://sandbox-api.safesky-network.com", UdpAddress("sandbox-udp.safesky-network.com", 52100))

@JvmField
val PRODUCTION = Addresses("https://api.safesky-network.com", UdpAddress("udp.safesky-network.com", 52100))

/**
 * One position of one aircraft.
 *
 * Units: degrees for [latitude], [longitude] and [course] (true), metres above mean sea level for [altitude],
 * metres per second for [groundSpeed] and [verticalRate], metres for the accuracies. [lastUpdate] is the time
 * of the fix in seconds since the epoch (UTC); left empty, it is set when the position is sent. [id] is your
 * own stable identifier for the aircraft, at most 20 characters, never personal data. [rfIds] lists at most 3
 * identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).
 */
data class Position @JvmOverloads constructor(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double,
    val groundSpeed: Double,
    val course: Double,
    val aircraftType: String,
    val status: String = AIRBORNE,
    val lastUpdate: Long? = null,
    val verticalRate: Double? = null,
    val callSign: String? = null,
    val rfIds: List<String>? = null,
    val accuracy: Double? = null,
    val altitudeAccuracy: Double? = null,
) {
    /** This position with [lastUpdate] set to now (whole seconds) when it was left empty. */
    fun stamped(): Position =
        if (lastUpdate != null) this else copy(lastUpdate = System.currentTimeMillis() / 1000)

    /**
     * Checks what the library can check before sending, and throws [IllegalArgumentException] otherwise.
     * The API checks everything again.
     */
    fun validate() {
        require(id.isNotEmpty() && id.length <= 20 && id.all { it.code in 0x21..0x7e }) {
            "id: 1 to 20 printable ASCII characters without spaces"
        }
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0) { "latitude or longitude out of range" }
        require(aircraftType in SENDABLE_TYPES) { "aircraftType: one of ${SENDABLE_TYPES.joinToString(", ")}" }
        require(status == AIRBORNE || status == GROUNDED) { "status: AIRBORNE or GROUNDED" }
        require(rfIds == null || rfIds.size <= 3) { "rfIds: at most 3" }
        require(callSign == null || callSign.all { it.code < 0x80 }) { "callSign: ASCII characters only" }
    }

    /** The JSON object of the HTTPS body, with the API's field names. */
    internal fun toJson(): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        out["id"] = id
        out["latitude"] = Json.integral(latitude)
        out["longitude"] = Json.integral(longitude)
        out["altitude"] = Json.integral(altitude)
        out["last_update"] = lastUpdate
        out["ground_speed"] = Json.integral(groundSpeed)
        out["course"] = Json.integral(course)
        out["aircraft_type"] = aircraftType
        out["status"] = status
        if (verticalRate != null) out["vertical_rate"] = Json.integral(verticalRate)
        if (callSign != null) out["call_sign"] = callSign
        if (rfIds != null) out["rf_ids"] = rfIds
        if (accuracy != null) out["accuracy"] = Json.integral(accuracy)
        if (altitudeAccuracy != null) out["altitude_accuracy"] = Json.integral(altitudeAccuracy)
        return out
    }
}

/**
 * What an advisory announces (specification 4.9): an activity in an area, most often a drone operation, rather
 * than an aircraft in flight. [radius] is in metres from the centre and always holds the whole area, so it is the
 * safe side when you draw a circle only. [remarks] is free text from the operator, for display. [area] is the
 * outline as the API wrote it, a GeoJSON geometry object (`type` and `coordinates`, a `Polygon` or a
 * `MultiPolygon`), absent for an area around a point. Over HTTPS an advisory carries all three; over UDP, the
 * [radius] only, when the reply carries it (never [remarks] or [area]).
 */
data class Advisory @JvmOverloads constructor(
    val radius: Int? = null,
    val remarks: String? = null,
    val area: Map<String, Any?>? = null,
) {
    companion object {
        /** The `advisory` object of an HTTPS item, with the API's field names. */
        @JvmStatic
        fun fromJson(d: Map<String, Any?>): Advisory {
            @Suppress("UNCHECKED_CAST")
            val area = d["area"] as? Map<String, Any?>
            return Advisory(
                radius = (d["radius"] as? Number)?.toInt(),
                remarks = d["remarks"] as? String,
                area = area,
            )
        }
    }
}

/**
 * One item of the traffic around you: an aircraft, or an advisory (an activity announced in an area, told apart
 * by [transponderType] `ADVISORY` and carrying its [advisory]; the client keeps them in a list of their own).
 * [id] is the identifier the SafeSky Network shows, never the sender's own `id`. [distance] is in metres from
 * the point you asked about (absent for an area query). [advisory] is null for an aircraft; for an advisory it
 * holds the radius, the remarks and the outline over HTTPS, and over UDP the radius only, when the reply carries
 * it (null otherwise).
 */
data class TrafficItem @JvmOverloads constructor(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val altitude: Int?,
    val lastUpdate: Long,
    val groundSpeed: Double?,
    val course: Double?,
    val aircraftType: String,
    val status: String,
    val verticalRate: Double? = null,
    val callSign: String? = null,
    val transponderType: String? = null,
    val distance: Long? = null,
    val advisory: Advisory? = null,
) {
    /** Whether this item is an advisory rather than an aircraft: [transponderType] is `ADVISORY`. */
    val isAdvisory: Boolean get() = transponderType?.equals("ADVISORY", ignoreCase = true) == true

    companion object {
        /** An item of an HTTPS answer, with the API's field names. */
        @JvmStatic
        fun fromJson(d: Map<String, Any?>): TrafficItem = TrafficItem(
            id = d["id"] as? String ?: throw IllegalArgumentException("traffic item without id"),
            latitude = (d["latitude"] as Number).toDouble(),
            longitude = (d["longitude"] as Number).toDouble(),
            altitude = (d["altitude"] as? Number)?.toInt(),
            lastUpdate = (d["last_update"] as? Number)?.toLong() ?: 0L,
            groundSpeed = (d["ground_speed"] as? Number)?.toDouble(),
            course = (d["course"] as? Number)?.toDouble(),
            aircraftType = d["aircraft_type"] as? String ?: "UNKNOWN",
            status = d["status"] as? String ?: AIRBORNE,
            verticalRate = (d["vertical_rate"] as? Number)?.toDouble(),
            callSign = d["call_sign"] as? String,
            transponderType = d["transponder_type"] as? String,
            distance = (d["distance"] as? Number)?.toLong(),
            advisory = @Suppress("UNCHECKED_CAST") (d["advisory"] as? Map<String, Any?>)?.let { Advisory.fromJson(it) },
        )

        /**
         * Advisories apart (specification 12.4): every item of [traffic] whose transponder type is `ADVISORY`
         * joins [advisories], so an answer in the old shape (advisories among the aircraft) and a UDP reply give
         * the same two lists as the current HTTPS answer. Returns the aircraft, then the advisories.
         */
        internal fun apart(traffic: List<TrafficItem>, advisories: List<TrafficItem> = emptyList()):
            Pair<List<TrafficItem>, List<TrafficItem>> {
            val (found, aircraft) = traffic.partition { it.isAdvisory }
            return Pair(aircraft, if (found.isEmpty()) advisories else advisories + found)
        }
    }
}

/**
 * Why the API refused a message: [reason] is a stable key (specification 4.6), [field] names the offending
 * field when there is one, [message] explains it in plain words.
 */
data class Refusal(val status: Int, val reason: String, val field: String?, val message: String)

/**
 * The outcome of [Client.sendPosition].
 *
 * [accepted] is true when the API took the position, null when no answer came back over UDP (the datagram or
 * its reply was lost, or the API dropped a position sent too fast). [skipped] is true when the library did not
 * send at all because the same aircraft was sent less than a second ago, or a newer position of the same
 * aircraft replaced this one while it waited; [traffic] and [advisories] then repeat the last ones received for
 * it. [link] is the UDP link as the client sees it after this send (null over HTTPS).
 *
 * [traffic] holds aircraft only, nearest first. [advisories] holds the advisories around the position (activities
 * announced in an area, most often drone operations, specification 4.9), nearest first, empty when there is none:
 * over HTTPS with their [TrafficItem.advisory] whole, over UDP with its radius only when the reply carries it,
 * whichever way the answer came.
 */
data class SendResult @JvmOverloads constructor(
    val accepted: Boolean?,
    val traffic: List<TrafficItem> = emptyList(),
    val transport: Transport = Transport.UDP,
    val skipped: Boolean = false,
    val link: LinkStatus? = null,
    val advisories: List<TrafficItem> = emptyList(),
)

/** One position of a batch that the API refused, with its [index] in the list you sent. */
data class RefusedPosition(val index: Int, val id: String?, val reason: String, val field: String?, val message: String)

/**
 * The outcome of [Client.sendPositions]: how many positions were kept, and the refused ones with their index
 * in the list you sent.
 */
data class BatchResult(val acceptedCount: Int, val refused: List<RefusedPosition> = emptyList())

/**
 * The outcome of [Client.getTraffic]: the aircraft ([traffic]), the advisories around the point or in the box
 * ([advisories], activities announced in an area, with their [TrafficItem.advisory]; empty when there is none),
 * and the limits the API applied.
 */
data class TrafficResult @JvmOverloads constructor(
    val traffic: List<TrafficItem>,
    val limits: Map<String, Any?> = emptyMap(),
    val advisories: List<TrafficItem> = emptyList(),
)
