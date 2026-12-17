package app.safesky.network.android

import app.safesky.network.UdpAddress
import app.safesky.network.UdpTransportFailure
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

// The Android scenarios of sdk/README.md (A1 to A4) on the JVM: a fake of the system's routes stands in for
// ConnectivityManager, a local socket stands in for the API. No Android class runs here.

/** A cellular network of the fake system: records the bind, resolves on the loopback. */
private class FakeRoute(override val handle: Long) : Route {
    var bound: DatagramSocket? = null
    val resolved = mutableListOf<String>()

    override fun bind(socket: DatagramSocket) {
        bound = socket
    }

    override fun resolve(host: String): InetAddress {
        resolved.add(host)
        return InetAddress.getLoopbackAddress()
    }
}

/** The system as the tests script it. */
private class FakeRoutes : NetworkRoutes {
    var defaultHasInternet = true
    var cellular: FakeRoute? = null
    var cellularWaits = mutableListOf<Long>()

    override fun defaultRouteHasInternet() = defaultHasInternet

    override fun cellularRoute(waitMillis: Long): Route? {
        cellularWaits.add(waitMillis)
        return cellular
    }

    override fun currentCellularHandle(): Long? = cellular?.handle
}

class CellularAwareTransportTest {
    private lateinit var api: DatagramSocket
    private lateinit var address: UdpAddress
    private lateinit var routes: FakeRoutes
    private val datagram = "hello".toByteArray()

    @BeforeEach
    fun setUp() {
        api = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).apply { soTimeout = 2000 }
        address = UdpAddress("127.0.0.1", api.localPort)
        routes = FakeRoutes()
    }

    @AfterEach
    fun tearDown() = api.close()

    private fun received(): ByteArray {
        val packet = DatagramPacket(ByteArray(100), 100)
        api.receive(packet)
        return packet.data.copyOf(packet.length)
    }

    @Test
    fun a1_default_route_with_internet_is_used_as_it_is() {
        val cellular = FakeRoute(7).also { routes.cellular = it }
        val transport = CellularAwareTransport(address, routes, 1500)
        transport.open()
        transport.send(datagram)
        assertArrayEquals(datagram, received())
        assertFalse(transport.onCellular)
        assertNull(cellular.bound, "a default route with internet needs no binding")
        assertTrue(routes.cellularWaits.isEmpty(), "the cellular network is not even asked for")
        transport.close()
    }

    @Test
    fun a2_default_route_without_internet_binds_to_cellular() {
        routes.defaultHasInternet = false
        val cellular = FakeRoute(7).also { routes.cellular = it }
        val transport = CellularAwareTransport(address, routes, 1500)
        transport.open()
        assertTrue(transport.onCellular)
        assertEquals(listOf("127.0.0.1"), cellular.resolved, "the host is resolved through the cellular network")
        assertEquals(listOf(1500L), routes.cellularWaits)
        transport.send(datagram)
        assertArrayEquals(datagram, received())
        assertTrue(cellular.bound != null && !cellular.bound!!.isClosed, "the socket is the one bound")
        transport.close()
        assertTrue(cellular.bound!!.isClosed)
    }

    @Test
    fun a3_no_route_with_internet_is_offline() {
        routes.defaultHasInternet = false
        routes.cellular = null
        val transport = CellularAwareTransport(address, routes, 1500)
        val failure = assertThrows(UdpTransportFailure.Offline::class.java) { transport.open() }
        assertTrue(failure.message!!.contains("no network reaches the internet"))
        transport.close()
    }

    @Test
    fun a4_a_cellular_network_that_went_away_is_a_dead_socket() {
        routes.defaultHasInternet = false
        routes.cellular = FakeRoute(7)
        val transport = CellularAwareTransport(address, routes, 1500)
        transport.open()
        transport.send(datagram)
        assertArrayEquals(datagram, received())
        // Mobile data toggled, or coverage lost and regained: the system gives a new network.
        routes.cellular = FakeRoute(8)
        assertThrows(UdpTransportFailure.DeadSocket::class.java) { transport.send(datagram) }
        // The network is gone altogether: the same.
        routes.cellular = null
        assertThrows(UdpTransportFailure.DeadSocket::class.java) { transport.send(datagram) }
        transport.close()
    }

    @Test
    fun a_closed_transport_is_a_dead_socket() {
        val transport = CellularAwareTransport(address, routes, 1500)
        transport.open()
        transport.close()
        assertThrows(UdpTransportFailure.DeadSocket::class.java) { transport.send(datagram) }
    }

    @Test
    fun the_identity_names_the_handle_the_transport_and_the_internet() {
        assertEquals("100:cellular:internet", NetworkIdentity.of(100, "cellular", validated = true))
        assertEquals("100:wifi:no-internet", NetworkIdentity.of(100, "wifi", validated = false))
        // The same network reported twice has the same identity, so the client ignores the repeat (scenario S15).
        assertEquals(NetworkIdentity.of(100, "wifi", true), NetworkIdentity.of(100, "wifi", true))
    }
}
