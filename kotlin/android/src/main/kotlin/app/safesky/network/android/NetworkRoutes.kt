package app.safesky.network.android

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.net.DatagramSocket
import java.net.InetAddress

// The routes of the system, as the transport and the watcher see them. [NetworkRoutes] and [Route] are the seam:
// [ConnectivityRoutes] is the real one over ConnectivityManager; the tests inject fakes and never touch Android.

/** One network the UDP socket can be bound to. */
interface Route {
    /** The system's handle of the network: two reports with the same handle are the same network. */
    val handle: Long

    /** Binds [socket] to the network, so its datagrams take that route whatever the default route is. */
    fun bind(socket: DatagramSocket)

    /** Resolves [host] through the resolvers of the network, not those of the default route. */
    fun resolve(host: String): InetAddress
}

/** What the transport asks the system before it opens a socket and at every send. */
interface NetworkRoutes {
    /** Whether the default route reaches the internet (the system validated it). */
    fun defaultRouteHasInternet(): Boolean

    /**
     * The cellular network with internet, waiting at most [waitMillis] for the system to bring it up. Null when
     * none comes: no SIM, airplane mode, no coverage.
     */
    fun cellularRoute(waitMillis: Long): Route?

    /** The handle of the cellular network held now, null when it is gone (mobile data off, coverage lost). */
    fun currentCellularHandle(): Long?
}

/**
 * The identity of a network for [app.safesky.network.Client.notifyNetworkChanged]: the handle, the transport and
 * whether the system validated internet on it. The same network reported again gives the same identity, so the
 * core ignores the repeat; a change of validation is a change of route, so it counts.
 */
object NetworkIdentity {
    fun of(handle: Long, transport: String, validated: Boolean): String =
        "$handle:$transport:" + (if (validated) "internet" else "no-internet")

    /** The transport of [capabilities] in one word, for the identity. */
    fun transportName(capabilities: NetworkCapabilities): String = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
        else -> "other"
    }

    /** The identity of [network] with [capabilities], or null when the network cannot reach the internet. */
    fun of(network: Network, capabilities: NetworkCapabilities?): String? {
        if (capabilities == null || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
        return of(network.networkHandle, transportName(capabilities),
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }
}

/**
 * The real routes, over [ConnectivityManager]. [start] asks the system for a cellular network with internet and
 * keeps the request for the whole session, so a send never waits for the modem when the route is needed (the
 * SafeSky app does the same); [stop] releases it. The request alone brings no cost when the default route has
 * internet: the socket then stays on the default route.
 */
class ConnectivityRoutes(private val connectivity: ConnectivityManager) : NetworkRoutes {
    private val lock = Any()
    @Volatile private var cellular: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        synchronized(lock) {
            if (callback != null) return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val fresh = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    cellular = network
                }

                override fun onLost(network: Network) {
                    if (cellular == network) cellular = null
                }
            }
            callback = fresh
            try {
                connectivity.requestNetwork(request, fresh)
            } catch (e: RuntimeException) {
                // No permission to ask, or a limit on requests: the socket stays on the default route.
                callback = null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            callback = null
            cellular = null
        }
    }

    override fun defaultRouteHasInternet(): Boolean {
        val active = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(active) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    override fun cellularRoute(waitMillis: Long): Route? {
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        while (true) {
            cellular?.let { return AndroidRoute(it) }
            if (callback == null || System.nanoTime() >= deadline) return null
            Thread.sleep(50)
        }
    }

    override fun currentCellularHandle(): Long? = cellular?.networkHandle

    private class AndroidRoute(private val network: Network) : Route {
        override val handle: Long = network.networkHandle

        override fun bind(socket: DatagramSocket) = network.bindSocket(socket)

        override fun resolve(host: String): InetAddress = network.getByName(host)
    }
}
