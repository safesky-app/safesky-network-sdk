package app.safesky.network.engine

import app.safesky.network.AIRBORNE
import app.safesky.network.Advisory
import app.safesky.network.GROUNDED
import app.safesky.network.LinkObserver
import app.safesky.network.LinkState
import app.safesky.network.LinkStatus
import app.safesky.network.Position
import app.safesky.network.SendResult
import app.safesky.network.TrafficItem
import app.safesky.network.TrafficResult
import app.safesky.network.Transport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

// The shared traffic engine scenarios of sdk/README.md (E1 to E10), against a fake client and a fake clock.
// API specification 4.10.

private const val T0 = 1_796_292_000L

private fun aircraft(id: String, lastUpdate: Long, speed: Double = 50.0, status: String = AIRBORNE,
                     distance: Long? = null) =
    TrafficItem(id = id, latitude = 50.47, longitude = 4.75, altitude = 900, lastUpdate = lastUpdate,
        groundSpeed = speed, course = 270.0, aircraftType = "MOTORPLANE", status = status, distance = distance)

private fun advisory(id: String, lastUpdate: Long, radius: Int? = 500) =
    TrafficItem(id = id, latitude = 50.46, longitude = 4.79, altitude = 120, lastUpdate = lastUpdate,
        groundSpeed = 0.0, course = 0.0, aircraftType = "UAV", status = AIRBORNE, transponderType = "ADVISORY",
        advisory = radius?.let { Advisory(radius = it) })

private val OWN = Position(id = "my-plane-1", latitude = 50.47, longitude = 4.75, altitude = 900.0,
    groundSpeed = 45.0, course = 270.0, aircraftType = "MOTORPLANE", lastUpdate = T0)

/** The fake client: scripted answers, the calls it received, a link observer the test can fire. */
private class FakeClient : EngineClient {
    var next: SendResult = SendResult(accepted = true, transport = Transport.UDP)
    var traffic: TrafficResult = TrafficResult(emptyList())
    var observer: LinkObserver? = null
    var status = LinkStatus(LinkState.CONNECTING)
    val queriedIds = ArrayList<List<String>?>()
    val sentTransports = ArrayList<Transport>()

    override val linkStatus: LinkStatus get() = status
    override fun setLinkObserver(observer: LinkObserver) { this.observer = observer }
    override fun sendPosition(position: Position, transport: Transport, radius: Int?, altitudeDelta: Int?): SendResult {
        sentTransports.add(transport)
        return next
    }
    override fun getTraffic(latitude: Double, longitude: Double, radius: Int?, altitudeMin: Int?, altitudeMax: Int?,
                            ids: List<String>?): TrafficResult { queriedIds.add(ids); return traffic }
    override fun getTrafficInBox(minLatitude: Double, minLongitude: Double, maxLatitude: Double, maxLongitude: Double,
                                 altitudeMin: Int?, altitudeMax: Int?, ids: List<String>?): TrafficResult {
        queriedIds.add(ids); return traffic
    }
}

/** Records the callbacks. */
private class Recorder : TrafficEngineListener {
    val traffic = Collections.synchronizedList(ArrayList<Pair<List<String>, List<String>>>())
    val advisories = Collections.synchronizedList(ArrayList<Pair<List<String>, List<String>>>())
    val links = Collections.synchronizedList(ArrayList<LinkStatus>())
    val noReply = Collections.synchronizedList(ArrayList<Position>())
    override fun onTrafficUpdated(updated: List<String>, removed: List<String>) { traffic.add(updated to removed) }
    override fun onAdvisoriesUpdated(updated: List<String>, removed: List<String>) { advisories.add(updated to removed) }
    override fun onLinkStateChanged(status: LinkStatus) { links.add(status) }
    override fun onNoReply(position: Position) { noReply.add(position) }
}

class TrafficEngineTest {
    private var now = T0.toDouble()
    private val client = FakeClient()
    private val engine = TrafficEngine(client, TrafficEngineOptions(ownIds = setOf("my-plane-1"), clock = { now }))

    /** E1: a newer last_update replaces the stored item, an older one (a late part of a previous reply) is dropped. */
    @Test
    fun newerReplacesOlderIsDropped() {
        engine.merge(listOf(aircraft("A", T0 - 2)))
        engine.merge(listOf(aircraft("A", T0).copy(altitude = 1000)))
        assertEquals(1000, engine.aircraft("A")!!.item.altitude)
        engine.merge(listOf(aircraft("A", T0 - 1).copy(altitude = 700)))
        assertEquals(1000, engine.aircraft("A")!!.item.altitude)
        engine.merge(listOf(aircraft("A", T0).copy(altitude = 800)))   // the same last_update: dropped too
        assertEquals(1000, engine.aircraft("A")!!.item.altitude)
    }

    /** E2: missing from an answer, an aircraft ages, is removed past 45 s, and comes back with the next answer. */
    @Test
    fun missingAgesThenIsRemovedThenComesBack() {
        engine.merge(listOf(aircraft("A", T0), aircraft("B", T0)))
        now = T0 + 40.0
        engine.merge(listOf(aircraft("B", T0 + 40)))
        assertTrue(engine.tick().isEmpty)
        assertEquals(TrafficState.STALE, engine.aircraft("A")!!.state)
        now = T0 + 46.0
        assertEquals(Changes(removedAircraft = listOf("A")), engine.tick())
        assertNull(engine.aircraft("A"))
        assertNotNull(engine.aircraft("B"))
        engine.merge(listOf(aircraft("A", T0 + 46)))
        assertEquals(TrafficState.CURRENT, engine.aircraft("A")!!.state)
    }

    /** E3: the states at 29, 31 and 46 s, and the uncertainty radius, 0 on the ground. */
    @Test
    fun statesAndUncertainty() {
        engine.merge(listOf(aircraft("A", T0, speed = 50.0), aircraft("G", T0, speed = 5.0, status = GROUNDED)))
        val at29 = engine.aircraft("A", T0 + 29.0)!!
        assertEquals(TrafficState.CURRENT, at29.state)
        assertEquals(0.0, at29.uncertaintyRadiusMetres)
        assertEquals(29.0, at29.ageSeconds)
        val at31 = engine.aircraft("A", T0 + 31.0)!!
        assertEquals(TrafficState.STALE, at31.state)
        assertEquals(50.0 * 31, at31.uncertaintyRadiusMetres)
        assertEquals(0.0, engine.aircraft("G", T0 + 31.0)!!.uncertaintyRadiusMetres)
        assertNull(engine.aircraft("A", T0 + 46.0))
        assertTrue(engine.snapshot(T0 + 46.0).isEmpty())   // never an aircraft past removal, even before a tick
        assertEquals(T0.toDouble(), at29.seenAt)
    }

    /** E4: an advisory is kept while returned and removed 60 s after it stops coming. */
    @Test
    fun advisoryKeptWhileReturnedThenRemoved() {
        engine.merge(emptyList(), listOf(advisory("ADV", T0)))
        now = T0 + 50.0
        engine.merge(emptyList(), listOf(advisory("ADV", T0, radius = null)))   // the same, from a datagram
        now = T0 + 100.0
        assertTrue(engine.tick().isEmpty)
        val kept = engine.advisories().single()
        assertEquals(500, kept.advisory!!.radius)                               // the object stays
        assertEquals(T0 + 50.0, kept.lastSeen)
        assertTrue(engine.snapshot().isEmpty())                                  // apart from the aircraft
        now = T0 + 111.0
        assertEquals(Changes(removedAdvisories = listOf("ADV")), engine.tick())
        assertTrue(engine.advisories().isEmpty())
    }

    /** E4: a datagram that carries the radius only keeps the area and remarks of HTTPS and takes the new radius. */
    @Test
    fun advisoryRadiusFromADatagramKeepsTheArea() {
        val area = mapOf("type" to "Polygon", "coordinates" to listOf(listOf(listOf(4.35, 50.84), listOf(4.36, 50.84),
            listOf(4.36, 50.85), listOf(4.35, 50.84))))
        val https = advisory("ADV", T0).copy(advisory = Advisory(radius = 500, remarks = "Bridge survey", area = area))
        engine.merge(emptyList(), listOf(https))
        engine.merge(emptyList(), listOf(advisory("ADV", T0 + 5, radius = 450)))       // a datagram: radius only
        assertEquals(Advisory(radius = 450, remarks = "Bridge survey", area = area), engine.advisories().single().advisory)
        engine.merge(emptyList(), listOf(advisory("ADV", T0 + 5, radius = 440)))       // the same item seen again
        assertEquals(Advisory(radius = 440, remarks = "Bridge survey", area = area), engine.advisories().single().advisory)
        engine.merge(emptyList(), listOf(advisory("ADV", T0 + 10, radius = null)))     // a datagram without radius
        assertEquals(Advisory(radius = 440, remarks = "Bridge survey", area = area), engine.advisories().single().advisory)
        val outline = mapOf("type" to "Polygon", "coordinates" to emptyList<Any>())
        engine.merge(emptyList(), listOf(advisory("ADV", T0 + 15).copy(advisory = Advisory(radius = 300, area = outline))))
        assertEquals(Advisory(radius = 300, area = outline), engine.advisories().single().advisory)  // an area replaces
    }

    /** E4b: an advisory found among the aircraft (a datagram, an older server) goes to the advisories. */
    @Test
    fun advisoryAmongTheAircraftGoesApart() {
        engine.merge(listOf(aircraft("A", T0), advisory("ADV", T0)))
        assertEquals(listOf("A"), engine.snapshot().map { it.id })
        assertEquals(listOf("ADV"), engine.advisories().map { it.id })
    }

    /** E5: ownIds are never stored and are passed to every query. */
    @Test
    fun ownIdsNeverStoredAndPassed() {
        client.traffic = TrafficResult(listOf(aircraft("my-plane-1", T0), aircraft("A", T0)))
        engine.query(50.47, 4.75)
        engine.queryBox(50.0, 4.0, 51.0, 5.0)
        assertEquals(listOf(listOf("my-plane-1"), listOf("my-plane-1")), client.queriedIds)
        assertEquals(listOf("A"), engine.snapshot().map { it.id })
        val other = FakeClient()
        TrafficEngine(other, TrafficEngineOptions(clock = { now })).query(50.47, 4.75)
        assertEquals(listOf<List<String>?>(null), other.queriedIds)              // no own ids: none passed
    }

    /** E6: the listener is called once per merge with the right ids, and never inside the engine's lock. */
    @Test
    fun listenerOncePerMergeOutsideTheLock() {
        val recorder = Recorder()
        engine.setListener(recorder)
        engine.merge(listOf(aircraft("A", T0), aircraft("B", T0), aircraft("A", T0 - 5)), listOf(advisory("ADV", T0)))
        assertEquals(listOf(listOf("A", "B") to emptyList<String>()), recorder.traffic)
        assertEquals(listOf(listOf("ADV") to emptyList<String>()), recorder.advisories)
        engine.merge(listOf(aircraft("A", T0)))                                  // nothing new: no call
        assertEquals(1, recorder.traffic.size)

        // Inside the callback, another thread reads the engine: it would wait forever if the lock were held.
        val read = AtomicReference<Int>()
        engine.setListener(object : TrafficEngineListener {
            override fun onTrafficUpdated(updated: List<String>, removed: List<String>) {
                val t = thread { read.set(engine.snapshot().size) }
                t.join(TimeUnit.SECONDS.toMillis(2))
            }
        })
        engine.merge(listOf(aircraft("C", T0)))
        assertEquals(3, read.get())
        now = T0 + 46.0
        engine.setListener(recorder)
        engine.tick()
        assertEquals(listOf("A", "B", "C"), recorder.traffic.last().second)
    }

    /** The client's warnings still reach the app once the engine is attached (decided 10 December 2026). */
    @Test
    fun clientWarningsAreForwarded() {
        val fake = FakeClient()
        val e = TrafficEngine(fake, TrafficEngineOptions(clock = { now }))
        val warnings = mutableListOf<String>()
        e.setListener(object : TrafficEngineListener {
            override fun onLinkWarning(message: String) { warnings.add(message) }
        })
        fake.observer!!.warning!!("no network")
        assertEquals(listOf("no network"), warnings)
    }

    /** E7: two threads merging and reading never see a torn snapshot: each merge lands whole. */
    @Test
    fun noTornSnapshot() {
        val ids = (1..50).map { "N%02d".format(it) }
        val torn = AtomicReference<String?>(null)
        val writer = thread {
            for (g in 1..400L) engine.merge(ids.map { aircraft(it, T0 + g) }, receivedAt = (T0 + g).toDouble())
        }
        val reader = thread {
            while (writer.isAlive) {
                val picture = engine.snapshot(T0 + 1.0)
                if (picture.isNotEmpty() && picture.map { it.item.lastUpdate }.toSet().size != 1) {
                    torn.set("mixed generations in one snapshot")
                }
                if (picture.isNotEmpty() && picture.size != ids.size) torn.set("partial snapshot: ${picture.size}")
            }
        }
        writer.join(); reader.join()
        assertNull(torn.get())
        assertEquals(T0 + 400, engine.snapshot(T0 + 400.0).first().item.lastUpdate)
    }

    /** E8: an unanswered UDP send calls onNoReply; the engine passes the app's transport and merges the answer. */
    @Test
    fun noReplyOnUnansweredUdpSend() {
        val recorder = Recorder()
        engine.setListener(recorder)
        client.next = SendResult(accepted = null, transport = Transport.UDP)
        engine.send(OWN, Transport.UDP)
        assertEquals(listOf(OWN), recorder.noReply)
        client.next = SendResult(accepted = null, transport = Transport.UDP, skipped = true)
        engine.send(OWN, Transport.UDP)                                          // skipped for the cadence: no call
        client.next = SendResult(accepted = true, traffic = listOf(aircraft("A", T0, distance = 900)),
            transport = Transport.HTTPS, advisories = listOf(advisory("ADV", T0)))
        val result = engine.send(OWN, Transport.HTTPS)
        assertEquals(1, recorder.noReply.size)
        assertEquals(listOf(Transport.UDP, Transport.UDP, Transport.HTTPS), client.sentTransports)
        assertEquals(client.next, result)                                        // returned unchanged
        assertEquals(listOf("A"), engine.snapshot().map { it.id })
        assertEquals(listOf("ADV"), engine.advisories().map { it.id })
    }

    /** E9: the link state is forwarded from the client's observer, which close removes. */
    @Test
    fun linkStateForwarded() {
        val recorder = Recorder()
        engine.setListener(recorder)
        val observer = client.observer!!
        client.status = LinkStatus(LinkState.LOST, unansweredSends = 5, rebinds = 1, secondsSinceLastReply = 6.0)
        observer.stateChanged!!.invoke(LinkState.LOST)
        assertEquals(listOf(client.status), recorder.links)
        engine.close()
        assertTrue(client.observer !== observer)
        assertNull(client.observer!!.stateChanged)
    }

    /** E10: the picture is sorted by distance when the items carry one, the others after them by id. */
    @Test
    fun snapshotOrder() {
        engine.merge(listOf(aircraft("Z", T0), aircraft("B", T0, distance = 3000), aircraft("A", T0),
            aircraft("C", T0, distance = 1000)))
        assertEquals(listOf("C", "B", "A", "Z"), engine.snapshot().map { it.id })
        engine.clear()
        assertTrue(engine.snapshot().isEmpty())
    }
}
