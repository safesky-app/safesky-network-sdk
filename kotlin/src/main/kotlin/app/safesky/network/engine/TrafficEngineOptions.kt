package app.safesky.network.engine

/**
 * The parameters of a [TrafficEngine] (API specification 4.10). The defaults are the values of the integration
 * guide and of Showing traffic on a map; change them only with a reason.
 *
 * @param staleAfterSeconds age, from `last_update`, from which an aircraft is [TrafficState.STALE].
 * @param removeAfterSeconds age, from `last_update`, beyond which an aircraft is removed.
 * @param advisoryRemoveAfterSeconds seconds an advisory is kept after the last answer that held it.
 * @param ownIds the ids your app publishes its own aircraft under: passed to every traffic query as `ids`, and an
 *   item carrying one of them is never stored.
 * @param clock now, in seconds since the epoch (UTC), as `last_update` is. Injected by tests.
 */
data class TrafficEngineOptions @JvmOverloads constructor(
    val staleAfterSeconds: Double = 30.0,
    val removeAfterSeconds: Double = 45.0,
    val advisoryRemoveAfterSeconds: Double = 60.0,
    val ownIds: Set<String> = emptySet(),
    val clock: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    init {
        require(staleAfterSeconds >= 0 && removeAfterSeconds >= staleAfterSeconds) {
            "ageing: 0 <= staleAfterSeconds <= removeAfterSeconds"
        }
        require(advisoryRemoveAfterSeconds >= 0) { "advisoryRemoveAfterSeconds: 0 or more" }
    }
}
