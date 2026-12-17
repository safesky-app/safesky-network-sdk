package app.safesky.network.android

import android.app.ActivityManager

/**
 * The background diagnostic of the Android library (API specification 4.8, 14 December 2026): one warning when
 * a position goes out while the app runs in the background without a foreground service.
 *
 * No library can keep an app alive in flight: a foreground service of type `location` does, and without it Doze
 * and App Standby cut the network of a backgrounded app within minutes, whatever the socket does. What the
 * library can do is say so, once, where the app already listens: the check reads the importance of its own
 * process (`ActivityManager.getMyMemoryState`), and when the process is neither visible nor backed by a
 * foreground service of any type, it returns [MESSAGE] for the next position, then stays silent until the app
 * has been in the foreground or behind a foreground service again. The client passes the message to the link
 * observer's `warning` and to the log, outside the rate limit of the offline warnings.
 *
 * [AndroidNetwork.attach] installs it on the client (`AndroidNetworkOptions.warnInBackground`, on by default);
 * it is public so an app that does not use the rest of the library can install it with `Client.setSendCheck`.
 */
class BackgroundCheck internal constructor(private val importance: () -> Int) : () -> String? {

    /** Reads the importance of the app's own process. */
    constructor() : this({ ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance })

    @Volatile private var warned = false

    override fun invoke(): String? {
        // 100 is a visible app, 125 a process behind a foreground service of any type; above that, the system
        // may stop the process and its network whenever it wants.
        val inBackground = importance() > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
        if (!inBackground) {
            warned = false
            return null
        }
        if (warned) return null
        warned = true
        return MESSAGE
    }

    companion object {
        const val MESSAGE = "The app is in the background without a foreground service: Android cuts its network " +
            "within minutes and the positions stop. Run a foreground service of type location from take off to " +
            "landing (safesky-network-android README, What stays yours)."
    }
}
