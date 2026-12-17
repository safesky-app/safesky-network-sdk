package app.safesky.network.engine

import app.safesky.network.Advisory
import app.safesky.network.TrafficItem

/** How fresh an aircraft of the picture is, from the age of its fix (API specification 4.4 and 4.10). */
enum class TrafficState {
    /** Younger than `staleAfterSeconds` (30 s by default): draw it as it is. */
    CURRENT,
    /** From `staleAfterSeconds` to `removeAfterSeconds` (30 to 45 s by default): fade it, show its age. */
    STALE,
}

/**
 * One aircraft of the picture the engine holds.
 *
 * @param item the newest item the Network returned for it.
 * @param ageSeconds seconds since its `last_update`, the time of the fix.
 * @param state [TrafficState.CURRENT] or [TrafficState.STALE].
 * @param uncertaintyRadiusMetres 0 while current and for a `GROUNDED` aircraft; while stale, its ground speed
 *   times its age: how far it may be from where it is drawn.
 * @param seenAt when the engine stored this item, in seconds since the epoch, for an app that wants the age of
 *   the answer too.
 */
data class TrackedAircraft(
    val item: TrafficItem,
    val ageSeconds: Double,
    val state: TrafficState,
    val uncertaintyRadiusMetres: Double,
    val seenAt: Double,
) {
    val id: String get() = item.id
}

/**
 * One advisory: an activity announced in an area, kept apart from the aircraft (API specification 4.9 and 12.4).
 *
 * @param item the newest item the Network returned for it.
 * @param advisory its `advisory` object (radius, remarks, area) when an answer carried one: an HTTPS answer
 *   carries the area, a datagram the radius only, which updates the radius and keeps the remarks and area of the
 *   last HTTPS answer.
 * @param lastSeen when an answer last held it, in seconds since the epoch.
 */
data class TrackedAdvisory(
    val item: TrafficItem,
    val advisory: Advisory?,
    val lastSeen: Double,
) {
    val id: String get() = item.id
}

/** What a [TrafficEngine.tick] removed: the ids of the aircraft and of the advisories. */
data class Changes(
    val removedAircraft: List<String> = emptyList(),
    val removedAdvisories: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = removedAircraft.isEmpty() && removedAdvisories.isEmpty()
}
