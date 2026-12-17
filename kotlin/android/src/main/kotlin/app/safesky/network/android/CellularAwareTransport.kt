package app.safesky.network.android

import app.safesky.network.UdpAddress
import app.safesky.network.UdpTransport
import app.safesky.network.UdpTransportFailure
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * The UDP transport of the Android library: on the default route when it reaches the internet, bound to the
 * cellular network when it does not.
 *
 * A phone joined to the Wi-Fi of a traffic receiver (an ADS-B or FLARM receiver, an Aero-Tracker) has a default
 * route without internet: Android keeps that Wi-Fi as the default and does not fall back to cellular on its own,
 * unlike iOS. A plain socket then fails at every send for the whole flight. This transport asks the system at
 * every open which route to take, binds the socket to the cellular network when the default has no internet, and
 * resolves the host through that network's resolvers. When the cellular network it is bound to is gone, the next
 * send throws a dead socket failure, so the client replaces the socket at once on the current route (the SafeSky
 * app behaves the same).
 */
class CellularAwareTransport(
    private val address: UdpAddress,
    private val routes: NetworkRoutes,
    private val cellularWaitMillis: Long,
) : UdpTransport {
    private var socket: DatagramSocket? = null
    private var target: InetSocketAddress? = null
    private var route: Route? = null
    private val buffer = ByteArray(65535)

    /** Whether this flow is bound to the cellular network (false on the default route). */
    val onCellular: Boolean get() = route != null

    override fun open() {
        if (routes.defaultRouteHasInternet()) {
            // Resolved at every open: a rebind after a network change never reuses a stale address.
            target = InetSocketAddress(InetAddress.getByName(address.host), address.port)
            socket = DatagramSocket()
            return
        }
        val cellular = routes.cellularRoute(cellularWaitMillis)
            ?: throw UdpTransportFailure.Offline("UDP: no network reaches the internet (the default route has none, " +
                "and no cellular network came within $cellularWaitMillis ms)")
        val fresh = DatagramSocket()
        try {
            cellular.bind(fresh)
            target = InetSocketAddress(cellular.resolve(address.host), address.port)
        } catch (e: IOException) {
            fresh.close()
            throw e
        }
        socket = fresh
        route = cellular
    }

    override fun send(datagram: ByteArray) {
        val s = socket ?: throw UdpTransportFailure.DeadSocket("UDP: the socket is closed")
        route?.let {
            if (routes.currentCellularHandle() != it.handle) {
                throw UdpTransportFailure.DeadSocket("UDP: the cellular network the socket is bound to is gone")
            }
        }
        s.send(DatagramPacket(datagram, datagram.size, target))
    }

    override fun receive(timeoutMillis: Int): ByteArray? {
        val s = socket ?: throw UdpTransportFailure.DeadSocket("UDP: the socket is closed")
        s.soTimeout = maxOf(1, timeoutMillis)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            s.receive(packet)
            buffer.copyOf(packet.length)
        } catch (e: SocketTimeoutException) {
            null
        }
    }

    override fun drain() {
        val s = socket ?: return
        s.soTimeout = 1
        try {
            while (true) s.receive(DatagramPacket(buffer, buffer.size))
        } catch (e: IOException) {
            // Nothing left to read.
        }
    }

    override fun close() {
        socket?.close()
        socket = null
        target = null
        route = null
    }
}
