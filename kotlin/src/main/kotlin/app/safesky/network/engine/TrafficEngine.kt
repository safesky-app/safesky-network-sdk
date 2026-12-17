package app.safesky.network.engine

import app.safesky.network.Client
import app.safesky.network.LinkObserver
import app.safesky.network.LinkStatus
import app.safesky.network.GROUNDED
import app.safesky.network.Position
import app.safesky.network.SendResult
import app.safesky.network.TrafficItem
import app.safesky.network.TrafficResult
import app.safesky.network.Transport
import java.io.Closeable

/**
 * The store of the aircraft around the app, above a [Client] (API specification 4.10 and 12.5).
 *
 * It does what the integration guide asks every app that flies to do with the traffic: one store keyed by the
 * `id` the Network shows, merged from every reply and every query, an item replacing the stored one only when
 * its `last_update` is newer (so a late part of a previous reply changes nothing); the age of each aircraft, its
 * state and the radius it may have moved since; removal after the published delay; the advisories in a store of
 * their own; your own aircraft never in it; and callbacks when something changed or the link changed.
 *
 * What stays yours: the engine never chooses the transport (you pass it with each position), never switches to
 * HTTPS in the air, never resends a position, never publishes on its own, never extrapolates, never draws and
 * never decides the status of your aircraft. It schedules nothing and has no thread: it stores what your calls
 * bring back, and your drawing loop calls [tick] and [snapshot]. Every method runs on the caller's thread and is
 * synchronised, so the position loop and the drawing loop may call it from two threads. Calls that reach the
 * Network ([send], [query], [queryBox]) block as the client does: on Android, never from the main thread.
 *
 * The engine registers itself as the link observer of the client it wraps: listen to the link through
 * [TrafficEngineListener.onLinkStateChanged]. [close] removes it. The client stays yours to close.
 */
class TrafficEngine internal constructor(
    private val client: EngineClient,
    val options: TrafficEngineOptions,
) : Closeable {

    /** Wraps [client]; [options] as in [TrafficEngineOptions]. */
    @JvmOverloads
    constructor(client: Client, options: TrafficEngineOptions = TrafficEngineOptions()) :
        this(ClientAdapter(client), options)

    private class StoredAircraft(val item: TrafficItem, val seenAt: Double)
    private class StoredAdvisory(val item: TrafficItem, val advisory: app.safesky.network.Advisory?, val lastSeen: Double)

    private val lock = Any()
    private val aircraft = HashMap<String, StoredAircraft>()
    private val advisories = HashMap<String, StoredAdvisory>()
    @Volatile private var listener: TrafficEngineListener? = null
    private val ownIds: Set<String> = options.ownIds

    init {
        client.setLinkObserver(LinkObserver(
            stateChanged = { _ -> listener?.onLinkStateChanged(client.linkStatus) },
            // The client's warnings (no network for a while, for example) reach the app through the engine too.
            warning = { message -> listener?.onLinkWarning(message) },
        ))
    }

    // ------------------------------------------------------------ calls that reach the Network

    /**
     * Sends one position with the [transport] your app chose, merges the traffic and the advisories of the
     * answer, and returns the result unchanged. An unanswered UDP send calls
     * [TrafficEngineListener.onNoReply]. A refusal throws, as the client does.
     */
    @JvmOverloads
    fun send(position: Position, transport: Transport, radius: Int? = null, altitudeDelta: Int? = null): SendResult {
        val result = client.sendPosition(position, transport, radius, altitudeDelta)
        if (!result.skipped && result.transport == Transport.UDP && result.accepted == null) {
            listener?.onNoReply(position)
        }
        merge(result.traffic, result.advisories)
        return result
    }

    /** The traffic around a point, over HTTPS, with [TrafficEngineOptions.ownIds] as `ids`; merged, then returned. */
    @JvmOverloads
    fun query(latitude: Double, longitude: Double, radius: Int? = null, altitudeMin: Int? = null,
              altitudeMax: Int? = null): TrafficResult {
        val result = client.getTraffic(latitude, longitude, radius, altitudeMin, altitudeMax, idsToPass())
        merge(result.traffic, result.advisories)
        return result
    }

    /** The traffic in a box of any size, as [query]: the box a map shows, at every zoom. */
    @JvmOverloads
    fun queryBox(minLatitude: Double, minLongitude: Double, maxLatitude: Double, maxLongitude: Double,
                 altitudeMin: Int? = null, altitudeMax: Int? = null): TrafficResult {
        val result = client.getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, altitudeMin,
            altitudeMax, idsToPass())
        merge(result.traffic, result.advisories)
        return result
    }

    private fun idsToPass(): List<String>? = if (ownIds.isEmpty()) null else ownIds.toList()

    // ------------------------------------------------------------ the store

    /**
     * The `advisory` object to keep when an item of a known advisory comes in. None: the stored one stays. The
     * radius only (a UDP reply): the stored remarks and area stay, with the new radius. Anything with an area or
     * remarks (an HTTPS answer): it replaces the stored one.
     */
    private fun keptAdvisory(incoming: app.safesky.network.Advisory?, stored: app.safesky.network.Advisory?) =
        when {
            incoming == null -> stored
            stored != null && incoming.area == null && incoming.remarks == null &&
                (stored.area != null || stored.remarks != null) -> stored.copy(radius = incoming.radius ?: stored.radius)
            else -> incoming
        }

    /**
     * Feeds items your app obtained itself (its own socket through `Datagrams`, for example). An item that is an
     * advisory (`transponder_type` `ADVISORY`) goes to the advisories whichever list holds it. [receivedAt] is
     * when the answer came, in seconds since the epoch; now by default.
     */
    @JvmOverloads
    fun merge(traffic: List<TrafficItem>, advisories: List<TrafficItem> = emptyList(), receivedAt: Double? = null) {
        val at = receivedAt ?: options.clock()
        val updatedAircraft = ArrayList<String>()
        val updatedAdvisories = ArrayList<String>()
        synchronized(lock) {
            for (item in traffic + advisories) {
                if (item.id in ownIds) continue
                if (item.isAdvisory) {
                    val stored = this.advisories[item.id]
                    if (stored == null || item.lastUpdate > stored.item.lastUpdate) {
                        this.advisories[item.id] = StoredAdvisory(item, keptAdvisory(item.advisory, stored?.advisory), at)
                        updatedAdvisories.add(item.id)
                    } else {
                        // The same advisory, still announced: kept, and seen now.
                        this.advisories[item.id] = StoredAdvisory(stored.item, keptAdvisory(item.advisory, stored.advisory),
                            maxOf(stored.lastSeen, at))
                    }
                } else {
                    val stored = aircraft[item.id]
                    if (stored == null || item.lastUpdate > stored.item.lastUpdate) {
                        aircraft[item.id] = StoredAircraft(item, at)
                        updatedAircraft.add(item.id)
                    }
                }
            }
        }
        val l = listener ?: return
        if (updatedAircraft.isNotEmpty()) l.onTrafficUpdated(updatedAircraft, emptyList())
        if (updatedAdvisories.isNotEmpty()) l.onAdvisoriesUpdated(updatedAdvisories, emptyList())
    }

    /**
     * Ages the stores: removes the aircraft older than [TrafficEngineOptions.removeAfterSeconds] and the
     * advisories not seen for [TrafficEngineOptions.advisoryRemoveAfterSeconds]. Returns the ids removed. Called by
     * your drawing loop or your timer.
     */
    @JvmOverloads
    fun tick(now: Double? = null): Changes {
        val t = now ?: options.clock()
        val removedAircraft = ArrayList<String>()
        val removedAdvisories = ArrayList<String>()
        synchronized(lock) {
            val a = aircraft.entries.iterator()
            while (a.hasNext()) {
                val e = a.next()
                if (t - e.value.item.lastUpdate > options.removeAfterSeconds) {
                    removedAircraft.add(e.key)
                    a.remove()
                }
            }
            val v = advisories.entries.iterator()
            while (v.hasNext()) {
                val e = v.next()
                if (t - e.value.lastSeen > options.advisoryRemoveAfterSeconds) {
                    removedAdvisories.add(e.key)
                    v.remove()
                }
            }
        }
        removedAircraft.sort()
        removedAdvisories.sort()
        val l = listener
        if (l != null) {
            if (removedAircraft.isNotEmpty()) l.onTrafficUpdated(emptyList(), removedAircraft)
            if (removedAdvisories.isNotEmpty()) l.onAdvisoriesUpdated(emptyList(), removedAdvisories)
        }
        return Changes(removedAircraft, removedAdvisories)
    }

    /**
     * The picture: every aircraft not past removal, with its age, state and uncertainty radius. Sorted by
     * distance when the items carry one, the others after them by `id`.
     */
    @JvmOverloads
    fun snapshot(now: Double? = null): List<TrackedAircraft> {
        val t = now ?: options.clock()
        val stored = synchronized(lock) { ArrayList(aircraft.values) }
        return stored.mapNotNull { track(it, t) }
            .sortedWith(compareBy<TrackedAircraft>({ it.item.distance == null }, { it.item.distance }, { it.id }))
    }

    /** The advisories, with their `advisory` object when an answer carried one, nearest first when known, else by `id`. */
    @JvmOverloads
    fun advisories(now: Double? = null): List<TrackedAdvisory> {
        val t = now ?: options.clock()
        val stored = synchronized(lock) { ArrayList(advisories.values) }
        return stored.filter { t - it.lastSeen <= options.advisoryRemoveAfterSeconds }
            .map { TrackedAdvisory(it.item, it.advisory, it.lastSeen) }
            .sortedWith(compareBy<TrackedAdvisory>({ it.item.distance == null }, { it.item.distance }, { it.id }))
    }

    /** One aircraft, for a tap; null when it is not in the picture. */
    @JvmOverloads
    fun aircraft(id: String, now: Double? = null): TrackedAircraft? {
        val t = now ?: options.clock()
        val stored = synchronized(lock) { aircraft[id] } ?: return null
        return track(stored, t)
    }

    private fun track(s: StoredAircraft, now: Double): TrackedAircraft? {
        val age = maxOf(0.0, now - s.item.lastUpdate)
        if (age > options.removeAfterSeconds) return null
        val stale = age >= options.staleAfterSeconds
        val radius = if (!stale || s.item.status == GROUNDED) 0.0 else (s.item.groundSpeed ?: 0.0) * age
        return TrackedAircraft(s.item, age, if (stale) TrafficState.STALE else TrafficState.CURRENT, radius, s.seenAt)
    }

    // ------------------------------------------------------------ listener and lifetime

    /** Registers what the app wants to hear; null removes it. Replaces the previous listener. */
    fun setListener(listener: TrafficEngineListener?) {
        this.listener = listener
    }

    /** Empties both stores. */
    fun clear() {
        synchronized(lock) {
            aircraft.clear()
            advisories.clear()
        }
    }

    /** Empties the stores and removes the engine's link observer from the client. The client stays open. */
    override fun close() {
        clear()
        listener = null
        client.setLinkObserver(LinkObserver())
    }
}

/** The calls of the client the engine uses: the seam the tests fake (API specification 4.10). */
internal interface EngineClient {
    val linkStatus: LinkStatus
    fun setLinkObserver(observer: LinkObserver)
    fun sendPosition(position: Position, transport: Transport, radius: Int?, altitudeDelta: Int?): SendResult
    fun getTraffic(latitude: Double, longitude: Double, radius: Int?, altitudeMin: Int?, altitudeMax: Int?,
                   ids: List<String>?): TrafficResult
    fun getTrafficInBox(minLatitude: Double, minLongitude: Double, maxLatitude: Double, maxLongitude: Double,
                        altitudeMin: Int?, altitudeMax: Int?, ids: List<String>?): TrafficResult
}

private class ClientAdapter(private val client: Client) : EngineClient {
    override val linkStatus: LinkStatus get() = client.linkStatus
    override fun setLinkObserver(observer: LinkObserver) = client.setLinkObserver(observer)
    override fun sendPosition(position: Position, transport: Transport, radius: Int?, altitudeDelta: Int?) =
        client.sendPosition(position, transport, radius, altitudeDelta)
    override fun getTraffic(latitude: Double, longitude: Double, radius: Int?, altitudeMin: Int?, altitudeMax: Int?,
                            ids: List<String>?) =
        client.getTraffic(latitude, longitude, radius, altitudeMin, altitudeMax, ids)
    override fun getTrafficInBox(minLatitude: Double, minLongitude: Double, maxLatitude: Double, maxLongitude: Double,
                                 altitudeMin: Int?, altitudeMax: Int?, ids: List<String>?) =
        client.getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, altitudeMin, altitudeMax, ids)
}
