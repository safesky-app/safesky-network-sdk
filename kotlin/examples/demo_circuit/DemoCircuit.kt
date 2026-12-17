/*
 * Flies a demo circuit against the SafeSky Network API sandbox.
 *
 * A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
 * the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
 * descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
 * turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
 * take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
 *
 *     export SAFESKY_NETWORK_KEY=ssn_test_...
 *     gradle demoCircuit
 *     gradle demoCircuit --args="--fault knots"            # see the check catch a wrong unit
 *     gradle demoCircuit --args="--engine"                 # every send through the traffic engine
 *
 * The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
 * the check, and never lets them be used for a submission, which needs flights of your own integration (API
 * specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
 * a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
 * aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.
 */
package app.safesky.network.examples.democircuit

import app.safesky.network.AIRBORNE
import app.safesky.network.Client
import app.safesky.network.GROUNDED
import app.safesky.network.Position
import app.safesky.network.RefusedException
import app.safesky.network.Transport
import app.safesky.network.UdpLayout
import app.safesky.network.engine.TrafficEngine
import app.safesky.network.engine.TrafficEngineOptions
import app.safesky.network.engine.TrafficState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

private const val EARTH_RADIUS = 6371000.0
private const val NOTICE_SECONDS = 10.0 // the landing notice: GROUNDED positions after the landing, then nothing
private const val CLIMB_RATE = 3.0 // metres per second, up and down
private val FAULTS = listOf("knots", "feet", "fpm", "ellipsoid", "jump", "new-id")
private const val CALL_SIGN = "DEMO" // marks a demo flight for the technical check: scored, never used for a submission

// The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
// whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
// everywhere or nowhere.
private val ROUTE = listOf(
    0.0 to 0.0, 2000.0 to 0.0, 5500.0 to -2500.0, 8000.0 to 2500.0, 4500.0 to 6000.0, 1500.0 to 1500.0,
    -1500.0 to 1500.0, -1500.0 to 0.0, 0.0 to 0.0,
)
private const val TURN_RATE = 3 * Math.PI / 180 // a rate one turn, radians per second

private val USAGE = """usage: demoCircuit [--help] [--key KEY] [--lat LAT] [--lng LNG] [--elevation ELEVATION]
                   [--heading HEADING] [--height HEIGHT] [--speed SPEED] [--minutes MINUTES]
                   [--interval INTERVAL] [--id ID] [--type TYPE] [--fault FAULT]
                   [--transport {udp,https}] [--layout {binary,text}] [--engine]

Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,
a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.

options:
  --help                 show this help message and exit
  --key KEY              a sandbox key, ssn_test_... (default: SAFESKY_NETWORK_KEY)
  --lat LAT              airfield latitude, degrees (default: 50.56814, Baisy-Thy EBBY)
  --lng LNG              airfield longitude, degrees (default: 4.435219)
  --elevation ELEVATION  airfield elevation, metres AMSL (above mean sea level) (default: 160)
  --heading HEADING      take off and landing heading, degrees true (default: 250)
  --height HEIGHT        height of the tour above the airfield, metres (default: 400)
  --speed SPEED          ground speed in the air, metres per second (default: 30)
  --minutes MINUTES      time in the air, the route scaled to it (default: 16)
  --interval INTERVAL    seconds between two positions, 1 at least (default: 1)
  --id ID                your identifier for the aircraft (default: demo-circuit-1)
  --type TYPE            aircraft type, for example GLIDER or PARA_GLIDER (default: MOTORPLANE)
  --fault FAULT          reproduce one classic mistake: ${FAULTS.joinToString(", ")}
  --transport {udp,https}  udp, as an app on board sends; https for a desk test (default: udp)
  --layout {binary,text}   UDP layout (default: binary)
  --engine               send through the traffic engine and print the picture it holds every 5 seconds"""

/** The point [distance] metres away from (lat, lng) on [bearing] degrees. */
private fun destination(lat: Double, lng: Double, bearing: Double, distance: Double): Pair<Double, Double> {
    val d = distance / EARTH_RADIUS
    val b = Math.toRadians(bearing)
    val p1 = Math.toRadians(lat)
    val l1 = Math.toRadians(lng)
    val p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b))
    val l2 = l1 + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2))
    return Math.toDegrees(p2) to ((Math.toDegrees(l2) + 540) % 360 - 180)
}

/** Initial bearing from the first point to the second, degrees clockwise from true north. */
private fun bearing(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dl = Math.toRadians(lng2 - lng1)
    val y = Math.sin(dl) * Math.cos(p2)
    val x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl)
    return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360
}

/** What the aircraft reports at one instant, before any fault. */
private data class Sample(
    val id: String,
    val latitude: Double,
    val longitude: Double,
    val altitude: Double,
    val groundSpeed: Double,
    val course: Double,
    val verticalRate: Double,
    val status: String,
    /** Seconds since take off, null on the ground. */
    val airborneSeconds: Double?,
)

/** One leg of the route between two of its points, as a length and a unit vector (f, l). */
private class Leg(val length: Double, val f: Double, val l: Double)

/** One piece of the flown route: a straight line or an arc of the turn radius. */
private sealed class Segment(val length: Double) {
    /** From (f, l) along the unit vector (uf, ul). */
    class Line(length: Double, val f: Double, val l: Double, val uf: Double, val ul: Double) : Segment(length)

    /** Around the centre (cf, cl) from the angle [start], turning left when [sign] is 1 and right when -1. */
    class Arc(length: Double, val cf: Double, val cl: Double, val start: Double, val sign: Double) : Segment(length)
}

/** The route flown at [speed] for about [airborneSeconds]: its [length] and the point (f, l) at a distance along it. */
private class Route(airborneSeconds: Double, speed: Double) {
    private val segments = mutableListOf<Segment>()
    private val radius: Double
    val length: Double

    init {
        val legs = (1 until ROUTE.size).map { i ->
            val df = ROUTE[i].first - ROUTE[i - 1].first
            val dl = ROUTE[i].second - ROUTE[i - 1].second
            val length = Math.hypot(df, dl)
            Leg(length, df / length, dl / length)
        }
        // The signed turn at each inner point, left positive.
        val turns = (1 until legs.size).map { i ->
            val a = legs[i - 1]
            val b = legs[i]
            Math.atan2(a.f * b.l - a.l * b.f, a.f * b.f + a.l * b.l)
        }
        fun half(i: Int): Double = if (i >= 0 && i < turns.size) Math.tan(Math.abs(turns[i]) / 2) else 0.0
        val p = legs.sumOf { it.length }
        val g = turns.sumOf { 2 * Math.tan(Math.abs(it) / 2) - Math.abs(it) }
        val f = legs.indices.minOf { legs[it].length / (half(it - 1) + half(it)) }
        // Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
        // otherwise the largest radius they hold.
        val want = airborneSeconds * speed
        val r0 = speed / TURN_RATE
        var k = (want + r0 * g) / p
        var r = r0
        if (r0 > k * f) {
            k = want / (p - f * g)
            r = k * f
        }
        radius = r
        var cursorF = 0.0
        var cursorL = 0.0
        for ((i, a) in legs.withIndex()) {
            val vf = ROUTE[i + 1].first * k
            val vl = ROUTE[i + 1].second * k
            val t = r * half(i)
            val t1f = vf - a.f * t
            val t1l = vl - a.l * t
            segments += Segment.Line(Math.hypot(t1f - cursorF, t1l - cursorL), cursorF, cursorL, a.f, a.l)
            if (i == turns.size) break
            val d = turns[i]
            val sign = Math.signum(d)
            val b = legs[i + 1]
            val cf = t1f - sign * a.l * r
            val cl = t1l + sign * a.f * r
            segments += Segment.Arc(r * Math.abs(d), cf, cl, Math.atan2(t1l - cl, t1f - cf), sign)
            cursorF = vf + b.f * t
            cursorL = vl + b.l * t
        }
        length = segments.sumOf { it.length }
    }

    fun at(distance: Double): Pair<Double, Double> {
        var s = distance
        for ((n, g) in segments.withIndex()) {
            if (s <= g.length || n == segments.size - 1) {
                return when (g) {
                    is Segment.Line -> (g.f + g.uf * s) to (g.l + g.ul * s)
                    is Segment.Arc -> {
                        val th = g.start + g.sign * s / radius
                        (g.cf + radius * Math.cos(th)) to (g.cl + radius * Math.sin(th))
                    }
                }
            }
            s -= g.length
        }
        return 0.0 to 0.0
    }
}

/**
 * The flight as a function of the time since the first position, in seconds: what the aircraft reports before any
 * fault. It takes off from the airfield, flies the route and lands where it took off.
 */
private class Circuit(
    private val lat: Double, private val lng: Double, private val elevation: Double,
    private val heading: Double, private val height: Double, private val speed: Double, minutes: Double,
) {
    private val route = Route(minutes * 60, speed)
    val airborne = route.length / speed
    // Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
    val total = airborne + NOTICE_SECONDS
    private val climb = height / CLIMB_RATE

    private fun at(tau: Double): Pair<Double, Double> {
        val (f, l) = route.at(Math.min(route.length, speed * tau))
        return destination(lat, lng, heading - Math.toDegrees(Math.atan2(l, f)), Math.hypot(f, l))
    }

    fun sample(t: Double, id: String): Sample {
        if (t > airborne) {
            return Sample(id, lat, lng, elevation, 0.0, 0.0, 0.0, GROUNDED, null)
        }
        val tau = t
        val here = at(tau)
        // The course looks one second ahead, or one second back at the end of the route.
        val (from, to) = if (tau + 1 <= airborne) here to at(tau + 1) else at(tau - 1) to here
        val altitude = when {
            tau < climb -> elevation + CLIMB_RATE * tau
            tau > airborne - climb -> elevation + CLIMB_RATE * (airborne - tau)
            else -> elevation + height
        }
        val verticalRate = when {
            tau < climb -> CLIMB_RATE
            tau > airborne - climb -> -CLIMB_RATE
            else -> 0.0
        }
        val course = bearing(from.first, from.second, to.first, to.second)
        return Sample(id, here.first, here.second, altitude, speed, course, verticalRate, AIRBORNE, tau)
    }
}

/** One classic mistake, applied to what the aircraft reports (API specification 4.7). */
private fun applyFault(fault: String, p: Sample, t: Double, circuit: Circuit): Sample {
    var out = p
    if (fault == "knots") out = out.copy(groundSpeed = out.groundSpeed * 1.944)
    if (fault == "feet") out = out.copy(altitude = out.altitude * 3.281)
    if (fault == "ellipsoid") out = out.copy(altitude = out.altitude + 45)
    if (fault == "fpm") out = out.copy(verticalRate = out.verticalRate * 196.85)
    if (fault == "jump" && p.airborneSeconds != null && p.airborneSeconds > 0 && Math.round(p.airborneSeconds) % 120 == 0L) {
        val (jLat, jLng) = destination(p.latitude, p.longitude, 90.0, 2000.0)
        out = out.copy(latitude = jLat, longitude = jLng)
    }
    // A device that regenerates its id halfway keeps the new one until it is switched off.
    if (fault == "new-id" && t > circuit.airborne / 2) out = out.copy(id = "${p.id}-2")
    return out
}

private fun usageError(message: String): Nothing {
    System.err.println(USAGE.lineSequence().take(4).joinToString("\n"))
    System.err.println("demoCircuit: error: $message")
    exitProcess(2)
}

private fun format(value: Double): String =
    if (value == Math.floor(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()

private fun tenth(value: Double): Double = Math.round(value * 10) / 10.0

fun main(args: Array<String>) {
    val options = mutableMapOf(
        "key" to System.getenv("SAFESKY_NETWORK_KEY"), "lat" to "50.56814", "lng" to "4.435219", "elevation" to "160",
        "heading" to "250", "height" to "400", "speed" to "30", "minutes" to "16", "interval" to "1",
        "id" to "demo-circuit-1", "type" to "MOTORPLANE", "fault" to "", "transport" to "udp", "layout" to "binary",
    )
    var useEngine = false
    var i = 0
    while (i < args.size) {
        val arg = args[i]
        if (arg == "--help" || arg == "-h") {
            println(USAGE)
            exitProcess(0)
        }
        if (arg == "--engine") {
            useEngine = true
            i++
            continue
        }
        val (name, inline) = if (arg.startsWith("--") && arg.contains('=')) {
            arg.substring(2, arg.indexOf('=')) to arg.substring(arg.indexOf('=') + 1)
        } else {
            arg.removePrefix("--") to null
        }
        if (!arg.startsWith("--") || name !in options) usageError("unrecognized arguments: $arg")
        val value = inline ?: args.getOrNull(++i) ?: usageError("argument --$name: expected one argument")
        options[name] = value
        i++
    }
    fun number(name: String): Double =
        options[name]!!.toDoubleOrNull() ?: usageError("argument --$name: invalid float value: '${options[name]}'")
    val lat = number("lat")
    val lng = number("lng")
    val elevation = number("elevation")
    val heading = number("heading")
    val height = number("height")
    val speed = number("speed")
    val minutes = number("minutes")
    val interval = number("interval")
    val id = options["id"]!!
    val type = options["type"]!!
    val fault = options["fault"]!!
    if (fault.isNotEmpty() && fault !in FAULTS) {
        usageError("argument --fault: invalid choice: '$fault' (choose from ${FAULTS.joinToString(", ") { "'$it'" }})")
    }
    val transport = when (options["transport"]) {
        "udp" -> Transport.UDP
        "https" -> Transport.HTTPS
        "auto" -> usageError("--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.")
        else -> usageError("argument --transport: invalid choice: '${options["transport"]}' (choose from 'udp', 'https')")
    }
    val layout = when (options["layout"]) {
        "binary" -> UdpLayout.BINARY
        "text" -> UdpLayout.TEXT
        else -> usageError("argument --layout: invalid choice: '${options["layout"]}' (choose from 'binary', 'text')")
    }
    val key = options["key"]
    if (key == null || !key.startsWith("ssn_test_")) {
        System.err.println("Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.")
        exitProcess(2)
    }
    if (speed <= 0 || minutes <= 0) {
        System.err.println("--speed and --minutes: above 0.")
        exitProcess(2)
    }
    if (interval < 1) {
        System.err.println("--interval: 1 second at least, the cadence the API accepts per aircraft.")
        exitProcess(2)
    }

    val circuit = Circuit(lat, lng, elevation, heading, height, speed, minutes)
    val startedAt = System.currentTimeMillis()
    var sent = 0
    val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    Client(key, transport = transport, udpLayout = layout).use { client ->
        val via = if (transport == Transport.HTTPS) "HTTPS" else "UDP (${options["layout"]})"
        val withFault = if (fault.isNotEmpty()) ", with the fault \"$fault\"" else ""
        val withEngine = if (useEngine) ", through the traffic engine" else ""
        println("Flying ${Math.round(circuit.airborne / 60)} minutes from $lat, $lng (${format(elevation)} m) as $id over $via$withFault$withEngine.")
        // The traffic engine (API specification 4.10): it stores what each answer brings, ages it and removes it.
        // The flight is the same, so the technical check reads it as before.
        val engine = if (useEngine) TrafficEngine(client, TrafficEngineOptions(ownIds = setOf(id))) else null
        var lastPicture = 0L
        var step = 0
        while (true) {
            val t = step * interval
            if (t > circuit.total) break
            val p = applyFault(fault, circuit.sample(t, id), t, circuit)
            val position = Position(
                id = p.id, latitude = p.latitude, longitude = p.longitude, altitude = Math.round(p.altitude).toDouble(),
                groundSpeed = tenth(p.groundSpeed), course = tenth(p.course), aircraftType = type,
                status = p.status, verticalRate = tenth(p.verticalRate), callSign = CALL_SIGN,
                lastUpdate = System.currentTimeMillis() / 1000,
            )
            val result = try {
                engine?.send(position, transport) ?: client.sendPosition(position, transport)
            } catch (e: RefusedException) {
                System.err.println("Refused: ${e.reason} (${e.field}): ${e.refusal.message}")
                exitProcess(1)
            }
            sent++
            val nearest = result.traffic.filter { it.distance != null }.minByOrNull { it.distance!! }
            var state = if (result.accepted == null) {
                "no answer (link ${result.link?.state?.name?.lowercase(Locale.ROOT) ?: "unknown"})"
            } else {
                "${result.traffic.size} aircraft around"
            }
            if (nearest != null) {
                state += ", nearest ${nearest.callSign ?: nearest.id} at " +
                    String.format(Locale.ROOT, "%.1f", nearest.distance!! / 1000.0) + " km"
            }
            println(String.format(Locale.ROOT, "%s %-8s %.5f %.5f %d m %s", clock.format(Date()),
                position.status.lowercase(Locale.ROOT), position.latitude, position.longitude, position.altitude.toLong(), state))
            if (engine != null && System.currentTimeMillis() - lastPicture >= 5000) {
                lastPicture = System.currentTimeMillis()
                engine.tick()
                val picture = engine.snapshot()
                val stale = picture.count { it.state == TrafficState.STALE }
                val nearest = picture.filter { it.item.distance != null }.take(3).joinToString(", ") {
                    "${it.item.callSign ?: it.id} ${String.format(Locale.ROOT, "%.1f", it.item.distance!! / 1000.0)} km " +
                        "${Math.round(it.ageSeconds)} s"
                }
                println("  engine: ${picture.size - stale} current, $stale stale, ${engine.advisories().size} advisories, " +
                    "link ${client.linkStatus.state.name.lowercase(Locale.ROOT)}" + if (nearest.isEmpty()) "" else "; nearest $nearest")
            }
            // Stay on the planned clock, whatever a request took.
            val wait = startedAt + ((step + 1) * interval * 1000).toLong() - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
            step++
        }
    }
    println("Landed after $sent positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.")
}
