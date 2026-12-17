package app.safesky.network.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import app.safesky.network.Client
import app.safesky.network.DatagramTransport
import java.io.Closeable

/**
 * The options of [AndroidNetwork.attach].
 *
 * @param watchNetwork whether the system's default network callback becomes the platform signal of the client
 *   (`notifyNetworkChanged`), with repeats of the same network ignored.
 * @param cellularWhenDefaultRouteHasNoInternet whether the UDP socket is bound to the cellular network when the
 *   default route has no internet (a receiver's Wi-Fi), and resolved through it.
 * @param cellularWait seconds a socket open may wait for the system to bring the cellular network up. Keep it
 *   under the rebind limit of the client (10 s by default), so an open never overruns it.
 * @param warnInBackground whether the client warns once, through its link observer and the log, when a position
 *   goes out while the app is in the background without a foreground service ([BackgroundCheck]).
 */
data class AndroidNetworkOptions @JvmOverloads constructor(
    val watchNetwork: Boolean = true,
    val cellularWhenDefaultRouteHasNoInternet: Boolean = true,
    val cellularWait: Double = 1.5,
    val warnInBackground: Boolean = true,
) {
    init {
        require(cellularWait >= 0) { "cellularWait: 0 or more" }
    }
}

/**
 * Attaches a [Client] to the network of the phone, so the client gets from Android what the Swift library gets
 * from iOS on its own:
 *
 * * **The platform signal.** The default network callback of the system (`onAvailable`, `onCapabilitiesChanged`)
 *   calls `notifyNetworkChanged` with the identity of the network, so a new network, a new transport or a route
 *   that gains or loses internet brings the next rebind forward, and the same network reported again (Android
 *   reports it at every change of its capabilities) changes nothing. A lost network is not a signal: a rebind
 *   without a route cannot help, the next network's report will.
 * * **The cellular route.** When the default route has no internet (the phone is on the Wi-Fi of a traffic
 *   receiver), the UDP socket is bound to the cellular network and the host resolved through it; when that
 *   network goes, the socket is replaced at once ([CellularAwareTransport]).
 *
 * One `AndroidNetwork` per client, for the life of the client:
 *
 * ```kotlin
 * val client = Client("ssn_live_...")
 * val network = AndroidNetwork.attach(applicationContext, client)
 * // ... the flight ...
 * network.close()
 * client.close()
 * ```
 *
 * It does not keep your app alive in the background: a foreground service of type `location` does (see the
 * README). It does tell you when that is missing: one warning per stay in the background without a foreground
 * service, through the client's link observer and the log ([BackgroundCheck]). It needs `ACCESS_NETWORK_STATE`
 * and `CHANGE_NETWORK_STATE`, which its manifest declares for you.
 */
class AndroidNetwork private constructor(
    private val connectivity: ConnectivityManager,
    private val client: Client,
    private val routes: ConnectivityRoutes?,
    private val backgroundCheck: BackgroundCheck?,
) : Closeable {
    private val lock = Any()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var closed = false

    private fun watch() {
        val fresh = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                report(network, connectivity.getNetworkCapabilities(network))
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                report(network, capabilities)
            }
        }
        synchronized(lock) {
            if (closed) return
            callback = fresh
        }
        try {
            connectivity.registerDefaultNetworkCallback(fresh)
        } catch (e: RuntimeException) {
            // Without ACCESS_NETWORK_STATE, or past the system's limit of callbacks: the client still recovers
            // from the replies alone, five seconds of silence later.
            synchronized(lock) { callback = null }
        }
    }

    private fun report(network: Network, capabilities: NetworkCapabilities?) {
        val identity = NetworkIdentity.of(network, capabilities) ?: return
        client.notifyNetworkChanged(identity)
    }

    /** Stops watching, releases the cellular request and gives the client back its plain socket. */
    override fun close() {
        val toUnregister: ConnectivityManager.NetworkCallback?
        synchronized(lock) {
            if (closed) return
            closed = true
            toUnregister = callback
            callback = null
        }
        toUnregister?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        if (backgroundCheck != null) client.setSendCheck(null)
        if (routes != null) {
            client.setUdpTransportFactory { DatagramTransport(it) }
            routes.stop()
        }
    }

    companion object {
        /**
         * Attaches [client] to the network of the phone. Call it once, after the client is created, from any
         * thread; close the result when the client is closed.
         */
        @JvmStatic
        @JvmOverloads
        fun attach(context: Context, client: Client, options: AndroidNetworkOptions = AndroidNetworkOptions()): AndroidNetwork {
            val connectivity = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val routes = if (options.cellularWhenDefaultRouteHasNoInternet) ConnectivityRoutes(connectivity) else null
            val backgroundCheck = if (options.warnInBackground) BackgroundCheck() else null
            val attached = AndroidNetwork(connectivity, client, routes, backgroundCheck)
            if (backgroundCheck != null) client.setSendCheck(backgroundCheck)
            if (routes != null) {
                routes.start()
                val waitMillis = (options.cellularWait * 1000).toLong()
                client.setUdpTransportFactory { CellularAwareTransport(it, routes, waitMillis) }
            }
            if (options.watchNetwork) attached.watch()
            return attached
        }
    }
}
