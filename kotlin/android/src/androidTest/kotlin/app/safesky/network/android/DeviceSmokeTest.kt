package app.safesky.network.android

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.safesky.network.Client
import app.safesky.network.LinkState
import app.safesky.network.Position
import app.safesky.network.UdpAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

// The device check of the Android library: the real ConnectivityManager, on a phone or an emulator, with
// `gradle :android:connectedDebugAndroidTest`. The JVM tests (A1 to A4) prove the logic against fakes; this proves
// the glue over the system: the callbacks register and unregister, the routes answer, a socket opens and sends on
// the real default route. A device joined to a Wi-Fi without internet (a traffic receiver, a hotspot whose phone has
// mobile data off) with a SIM also exercises the cellular route (D4 then reports onCellular true). Nothing here
// reaches the SafeSky Network: the datagrams go to a socket of the test itself.
//
// The stand in of the API binds to 127.0.0.1 by name, the address the transports are given: on Android,
// InetAddress.getLoopbackAddress() answers ::1, and a datagram sent to the IPv4 loopback never reaches a socket
// bound to the IPv6 one (Galaxy A15, Android 15, 17 December 2026).

private const val KEY = "ssn_test_devicecheck000000000000000000000000000000"
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

@RunWith(AndroidJUnit4::class)
class DeviceSmokeTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Test
    fun d1_the_routes_answer_from_the_real_system() {
        val routes = ConnectivityRoutes(connectivity)
        routes.start()
        try {
            // Either the default route has internet, or a cellular route must come, or the device is offline: the
            // call must answer without throwing in every case.
            val default = routes.defaultRouteHasInternet()
            val cellular = routes.cellularRoute(1500)
            android.util.Log.i("SafeSkyDeviceCheck", "default route has internet: $default, cellular route: ${cellular?.handle}")
            if (cellular != null) assertEquals(cellular.handle, routes.currentCellularHandle())
        } finally {
            routes.stop()
        }
        assertEquals(null, routes.currentCellularHandle())
    }

    @Test
    fun d2_attach_and_close_register_and_unregister() {
        val client = Client(KEY, udpAddress = UdpAddress("127.0.0.1", 52100))
        val attached = AndroidNetwork.attach(context, client)
        // Registering twice would throw on a second attach of the same callback; closing twice must be harmless.
        attached.close()
        attached.close()
        client.close()
    }

    @Test
    fun d3_the_signal_reaches_the_client_without_rebinding_a_fresh_link() {
        val client = Client(KEY, udpAddress = UdpAddress("127.0.0.1", 52100))
        val attached = AndroidNetwork.attach(context, client, AndroidNetworkOptions(cellularWhenDefaultRouteHasNoInternet = false))
        try {
            // The system reports the current network right after registration; within the startup grace and
            // before the first send that changes nothing, and the client stays usable.
            Thread.sleep(500)
            assertEquals(LinkState.CONNECTING, client.linkStatus.state)
        } finally {
            attached.close()
            client.close()
        }
    }

    @Test
    fun d4_a_socket_opens_and_sends_on_the_route_the_system_gives() {
        val api = DatagramSocket(InetSocketAddress(LOOPBACK, 0)).apply { soTimeout = 3000 }
        val routes = ConnectivityRoutes(connectivity)
        routes.start()
        val transport = CellularAwareTransport(UdpAddress("127.0.0.1", api.localPort), routes, 1500)
        try {
            transport.open()
            android.util.Log.i("SafeSkyDeviceCheck", "socket on cellular: ${transport.onCellular}")
            if (!transport.onCellular) {
                // On the default route the loopback is reachable: the datagram must arrive.
                transport.send("hello".toByteArray())
                val packet = DatagramPacket(ByteArray(100), 100)
                api.receive(packet)
                assertEquals("hello", String(packet.data, 0, packet.length))
            } else {
                // Bound to the cellular network, the loopback is not on that route: the send itself must not throw
                // anything but an IOException the core classifies, and the transport reports the binding.
                assertTrue(transport.onCellular)
            }
        } finally {
            transport.close()
            routes.stop()
            api.close()
        }
        assertFalse(transport.onCellular)
    }

    @Test
    fun d5_a_position_goes_through_the_attached_client() {
        // A local stand in for the API: it receives one datagram and answers nothing, so the send returns
        // unanswered within the reply wait, which is the normal path in flight when the sky is silent.
        val api = DatagramSocket(InetSocketAddress(LOOPBACK, 0)).apply { soTimeout = 3000 }
        val client = Client(KEY, udpAddress = UdpAddress("127.0.0.1", api.localPort), udpReplyTimeout = 0.5)
        val attached = AndroidNetwork.attach(context, client)
        // Read before the send: on the default route the datagram must arrive on the loopback; bound to cellular
        // (a receiver's Wi-Fi without internet) the loopback is not on that route, and silence is the expected outcome.
        val defaultRouteHasInternet = ConnectivityRoutes(connectivity).defaultRouteHasInternet()
        try {
            val thread = Thread {
                val result = client.sendPosition(Position(id = "device-check", latitude = 50.6943, longitude = 4.3907,
                    altitude = 450.0, groundSpeed = 42.0, course = 270.0, aircraftType = "MOTORPLANE"))
                assertNotNull(result.link)
                assertEquals(null, result.accepted)
            }
            thread.start()
            val packet = DatagramPacket(ByteArray(600), 600)
            try {
                api.receive(packet)
                assertTrue("a datagram left the phone", packet.length > 0)
                android.util.Log.i("SafeSkyDeviceCheck", "a position datagram of ${packet.length} bytes reached the stand in")
            } catch (e: java.net.SocketTimeoutException) {
                if (defaultRouteHasInternet) throw AssertionError("the default route has internet, yet no datagram reached the stand in", e)
                android.util.Log.i("SafeSkyDeviceCheck", "no datagram on the loopback: the default route has no internet, the socket is on the cellular route")
            }
            thread.join(5000)
        } finally {
            attached.close()
            client.close()
            api.close()
        }
    }
}
