package app.safesky.network.engine

import app.safesky.network.LinkStatus
import app.safesky.network.Position

/**
 * What the app wants to hear from a [TrafficEngine] (API specification 4.10). Every method does nothing by
 * default: override the ones you need.
 *
 * Each is called on the thread of the call that caused it (a send, a query, a merge, a tick), outside the
 * engine's lock, so it may read the engine. Hand the values to the main thread yourself to touch the UI.
 */
interface TrafficEngineListener {
    /** After a merge or a tick that changed the aircraft: the ids stored or replaced, and the ids removed. */
    fun onTrafficUpdated(updated: List<String>, removed: List<String>) {}

    /** After a merge or a tick that changed the advisories: the ids stored or replaced, and the ids removed. */
    fun onAdvisoriesUpdated(updated: List<String>, removed: List<String>) {}

    /** The UDP link changed state (API specification 4.8), forwarded from the client the engine wraps. */
    fun onLinkStateChanged(status: LinkStatus) {}

    /**
     * A warning of the client the engine wraps, forwarded as it comes (for example no network for a while), so
     * that attaching the engine never hides it from the app (decided 10 December 2026).
     */
    fun onLinkWarning(message: String) {}

    /** A UDP send came back unanswered (`accepted` null), so the app can show it. */
    fun onNoReply(position: Position) {}
}
