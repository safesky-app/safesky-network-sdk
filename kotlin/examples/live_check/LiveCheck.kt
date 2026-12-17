/*
 * Checks the library against the SafeSky Network API sandbox, one line per step, and exits with a non zero
 * status on anything unexpected.
 *
 *     gradle liveCheck --args="ssn_test_..."
 *     SAFESKY_NETWORK_KEY=ssn_test_... gradle liveCheck
 */
package app.safesky.network.examples.livecheck

import app.safesky.network.Client
import app.safesky.network.Position
import app.safesky.network.RefusedException
import app.safesky.network.Transport
import app.safesky.network.UdpLayout
import kotlin.system.exitProcess

private const val LANG = "kotlin"
private const val CALL_SIGN = "SDKTEST"

private var failures = 0

private fun pos(id: String, latitude: Double = 50.8798, altitude: Double = 450.0) = Position(
    id = id, latitude = latitude, longitude = 4.7005, altitude = altitude, groundSpeed = 42.0, course = 90.0,
    aircraftType = "MOTORPLANE", callSign = CALL_SIGN,
)

private fun check(name: String, ok: Boolean, detail: String) {
    println("${if (ok) "ok  " else "FAIL"} $name: $detail")
    if (!ok) failures++
}

/** Runs one step; an exception is a failure of that step, and the check goes on. */
private fun step(name: String, body: () -> Unit) {
    try {
        body()
    } catch (e: Exception) {
        check(name, false, "${e.javaClass.simpleName}: ${e.message}")
    }
}

private fun expectUnits(name: String, send: () -> Any) {
    try {
        send()
        check(name, false, "no refusal")
    } catch (e: RefusedException) {
        check(name, e.reason == "units", "${e.status} ${e.reason} ${e.field}")
    }
}

fun main(args: Array<String>) {
    val key = args.firstOrNull() ?: System.getenv("SAFESKY_NETWORK_KEY")
    if (key == null || !key.startsWith("ssn_test_")) {
        System.err.println("Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.")
        exitProcess(2)
    }
    Client(key).use { c ->
        step("health") {
            val health = c.health()
            check("health", health["ok"] == true, health.toString())
        }
        step("udp binary") {
            val r = c.sendPosition(pos("$LANG-udp-bin"))
            check("udp binary", r.accepted == true, "accepted ${r.accepted}, ${r.traffic.size} aircraft")
        }
        step("udp text") {
            Client(key, udpLayout = UdpLayout.TEXT).use { t ->
                val r = t.sendPosition(pos("$LANG-udp-txt", latitude = 50.8801))
                check("udp text", r.accepted == true, "accepted ${r.accepted}, ${r.traffic.size} aircraft")
            }
        }
        step("https") {
            val r = c.sendPosition(pos("$LANG-https", latitude = 50.8805), transport = Transport.HTTPS, radius = 5000)
            check("https", r.accepted == true,
                "accepted ${r.accepted}, ${r.traffic.size} aircraft; ${r.traffic.take(5).map { it.callSign }}")
        }
        step("batch") {
            val b = c.sendPositions((0 until 3).map { pos("$LANG-fleet-$it", latitude = 50.880 + it / 1000.0) })
            check("batch", b.acceptedCount == 3 && b.refused.isEmpty(),
                "${b.acceptedCount} accepted, ${b.refused.size} refused ${b.refused.map { it.reason }}")
        }
        Thread.sleep(3000)
        step("traffic around") {
            val tr = c.getTraffic(50.8798, 4.7005, 3000)
            val ours = tr.traffic.count { it.callSign == CALL_SIGN }
            check("traffic around", true, "${tr.traffic.size} aircraft, $CALL_SIGN: $ours, limits ${tr.limits}")
        }
        step("box") {
            val box = c.getTrafficInBox(50.5, 4.0, 51.0, 4.9)
            check("box", true, "${box.traffic.size} aircraft")
        }
        step("refusal over https") {
            expectUnits("refusal over https") {
                c.sendPosition(pos("$LANG-refused", altitude = 99999.0), transport = Transport.HTTPS)
            }
        }
        step("refusal over udp") {
            expectUnits("refusal over udp") { c.sendPosition(pos("$LANG-refused-udp", altitude = 20000.0)) }
        }
    }
    if (failures > 0) {
        println("$failures step(s) failed.")
        exitProcess(1)
    }
    println("All steps passed.")
}
