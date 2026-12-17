# SafeSky Network API for Kotlin

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It runs on Java 8 and later and on Android, and needs nothing but the Kotlin standard library. It only uses Java APIs that Android has too (no `java.net.http`, no `java.util.Base64`), and it works from Java as well. On Android, the Android library (`safesky-network-android`, in `android/`) adds what the system offers: the network callback as the signal of a change, and a socket that follows the internet when the phone is on a receiver's Wi-Fi. Read the Android section.

## Install

With Gradle, on a server or in a tool:

```kotlin
dependencies {
    implementation("app.safesky:safesky-network-kotlin:0.3.0")
}
```

In an Android app, the Android library brings the core with it:

```kotlin
dependencies {
    implementation("app.safesky:safesky-network-android:0.3.0")
}
```

Both come from Maven Central, so `mavenCentral()` in your repositories is all they need. With Maven, the group is `app.safesky` and the artifacts `safesky-network-kotlin` and `safesky-network-android`. The library, its sources and its javadoc jars are signed; the signing key of the SafeSky Team is published on the key servers.

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```kotlin
import app.safesky.network.Client
import app.safesky.network.Position

fun main() {
    Client("ssn_test_...").use { client ->
        val result = client.sendPosition(Position(
            id = "my-aircraft-1",          // your own identifier for this aircraft, never a name or an email
            latitude = 50.6943,
            longitude = 4.3907,
            altitude = 450.0,              // metres AMSL (above mean sea level)
            groundSpeed = 42.0,            // metres per second
            course = 270.0,                // degrees, true
            aircraftType = "MOTORPLANE",
        ))
        for (aircraft in result.traffic) {
            println("${aircraft.id} ${aircraft.aircraftType} ${aircraft.distance} m")
        }
    }
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

Every call blocks until it is done. On a server or in a script that is all you need; on Android, read the section below.

## Fly a demo circuit

From this folder:

```
export SAFESKY_NETWORK_KEY=ssn_test_...
gradle demoCircuit
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Options go in `--args`. Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it, for example `gradle demoCircuit --args="--fault knots"`. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`, and `--engine`, which sends every position through the [traffic engine](#the-traffic-engine) and prints every 5 seconds the picture it holds (aircraft by state, the three nearest with their age, the advisories, the link state). The flight is the same, so the check reads it as before.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `sendPosition` | `sendPosition`, `sendPositions`, `getTraffic`, `getTrafficInBox` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `accepted` is `null` and the next position follows | Retried, then `TransportException` |

```kotlin
val client = Client(key)                                    // UDP, binary layout
val client = Client(key, udpLayout = UdpLayout.TEXT)        // UDP, readable layout, for debugging
val client = Client(key, transport = Transport.HTTPS)       // HTTPS for every sendPosition
client.sendPosition(position, transport = Transport.HTTPS, radius = 10000)   // one call over HTTPS
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the phone stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `sendPosition` returns within the reply wait with `accepted == null`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not thrown. Only a refusal by the API, or an error that is not a network condition, throws.
* **The client hears when the network changes.** On Android the Android library forwards the system's network callback (see Android); elsewhere call `notifyNetworkChanged(networkId)` yourself with a value that names the network reported. The next send rebinds first, whatever the backoff, and the same network reported again is ignored. Without any signal the client still recovers, five seconds of silence later.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older returns `skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```kotlin
val result = client.sendPosition(position)
when (result.link?.state) {
    LinkState.CONNECTED -> showSafeSky(online = true)
    LinkState.DEGRADED, LinkState.LOST, LinkState.CONNECTING -> showSafeSky(online = false)  // recovering
    LinkState.KEY_REVOKED -> askToReplaceTheKey()                                            // the link works, the key does not
    null -> {}                                                                               // an HTTPS send
}

client.setLinkObserver(LinkObserver(
    stateChanged = { state -> handler.post { badge.update(state) } },
    warning = { message -> Log.w("SafeSky", message) },   // at most one per 30 s
))
```

`LinkState` is `CONNECTING` (no reply yet), `CONNECTED`, `DEGRADED` (unanswered sends, under five seconds of silence), `LOST` (five seconds without a reply, recovering) or `KEY_REVOKED`. `LinkStatus` adds `unansweredSends`, `rebinds` since the last reply and `secondsSinceLastReply`. The parameters are those of the API specification (section 4.8) and can be changed with `linkSupervision` at creation; keep the defaults unless you have a reason.

The JVM gives no errno, so the text of the exception decides the class, as the specification asks: offline (`Network is unreachable`, `ENETUNREACH`, `ENETDOWN`, `No route to host`, `Host is down`, `Cannot assign requested address`, `Connection refused`, `Connection reset`, `Operation not permitted` and `EPERM`, timeouts, `UnknownHostException`, `PortUnreachableException`) is quiet and counted; dead socket (`Socket is closed`, `Bad file descriptor`, `EBADF`, `ENOTCONN`, `EPIPE`) is replaced at once; anything else throws `TransportException`. Android writes the errno name in the message (`sendto failed: ENETUNREACH`), so both forms are matched.

## Android

Add the Android library (`app.safesky:safesky-network-android`, Android 7 and later) and attach the client to the network of the phone once, when you create it:

```kotlin
import app.safesky.network.Client
import app.safesky.network.android.AndroidNetwork

val client = Client("ssn_live_...")
val network = AndroidNetwork.attach(applicationContext, client)
// ... the flight ...
network.close()
client.close()
```

With that one line the client gets from Android what the Swift library gets from iOS on its own, and what the SafeSky app does in its own code:

* **The system tells the client when the network changes.** The default network callback (`onAvailable`, `onCapabilitiesChanged`) reaches `notifyNetworkChanged` with the identity of the network (its handle, its transport, whether it reaches the internet). A new network, Wi-Fi to cellular, or a route that gains or loses the internet brings the next rebind forward; the same network reported again, which Android does at every change of its capabilities, changes nothing. A lost network is not a signal: a rebind without a route cannot help, and the next network's report will.
* **The socket follows the internet, not the default route.** A phone joined to the Wi-Fi of a traffic receiver (an ADS-B or FLARM receiver, an Aero-Tracker) has a default route without internet, and Android keeps it, unlike iOS. A plain socket then fails at every send for the whole flight. The Android library asks the system at every open: when the default route reaches the internet, the socket stays on it; when it does not, the socket is bound to the cellular network and the host is resolved through it. The cellular network is requested once, when you attach, and held for the whole session, so no send waits for the modem.
* **A cellular network that goes away is replaced at once.** Mobile data toggled, coverage lost and regained: the system hands out a new network, and a socket bound to the old one would fail for good. The next send notices and the client replaces the socket on the spot, outside the backoff.

`AndroidNetworkOptions` turns each part off (`watchNetwork`, `cellularWhenDefaultRouteHasNoInternet`) and sets how long an open may wait for the cellular network (`cellularWait`, 1.5 s; keep it under the rebind limit of the client, 10 s). The library's manifest declares `INTERNET`, `ACCESS_NETWORK_STATE` and `CHANGE_NETWORK_STATE` for you, all three granted at install. Without the Android library, the core still runs on Android: call `notifyNetworkChanged("${network.networkHandle}:cellular")` yourself from `onAvailable` and `onCapabilitiesChanged`, and know that the receiver's Wi-Fi case is then yours to solve (`Network.bindSocket`).

### What stays yours

The client keeps the UDP link alive the way the SafeSky app does. These things no library can do for an app, and the SafeSky app does them itself:

1. **Keep the app alive in flight.** Run a foreground service of type `location` from take off to landing: the `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_LOCATION` permissions, `android:foregroundServiceType="location"` on the service, a notification the pilot sees. Without it, Doze and App Standby cut the network of a backgrounded app within minutes, and no socket logic can get around that. Some manufacturers go further and stop background apps on their own rules: test on the phones your pilots fly with, and tell them where to exempt your app from battery optimisation if needed. The library tells you when the service is missing: one warning per stay in the background, through the link observer and the log (`BackgroundCheck`, `AndroidNetworkOptions.warnInBackground` to turn it off).
2. **Keep sending.** The client recovers at the pace of your sends: it rebinds when a send goes unanswered, never from a timer. Send a position at every fix while airborne, about once a second (the client enforces at most one per second per aircraft), and recovery follows.
3. **Show the state to the pilot.** Read `LinkState` from each result or from a `LinkObserver` and show a small badge: connected, lost, or key refused. A pilot who knows the link is lost looks out more; one who believes it works trusts an empty map.
4. **Call the client off the main thread.** Every call waits for the network, and Android refuses network calls on the main thread. One client for the whole app (it keeps one UDP socket), called from one background thread or `Dispatchers.IO`, closed with its `AndroidNetwork` when the flight ends. The observer and the network callback run on the system's threads: hand values to the main thread yourself to touch the UI.
5. **Keep the key out of the app bundle where possible.** Anyone can unpack an app and read what it carries. Deliver the key from your own server after the user signs in and keep it in the Android Keystore, or send positions from your server over HTTPS. If a key leaks, replace it in the portal.
6. **Send the altitude AMSL (above mean sea level).** The API wants the altitude corrected as close as possible to AMSL. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), tens of metres away from AMSL in Europe, while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, use `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true. Before, compute it yourself from the ellipsoid height and a geoid model (AndroidX Core offers `AltitudeConverterCompat` for this).

Tips: test the recovery once during a sandbox flight by switching airplane mode on and off, and watch the state go lost, then connected within a few seconds of the network coming back; test the receiver case by joining a Wi-Fi without internet (a hotspot whose phone has mobile data off) and check the state stays connected; the library logs its offline warnings under the tag `app.safesky.network`, at most one per 30 seconds.

#### The foreground service, in short

What point 1 asks for, as a skeleton: the manifest, then a service that starts in the foreground with a notification the pilot sees, and starts the location updates and the client. Start it at take off (`ContextCompat.startForegroundService`) and stop it at landing; the notification channel `flight` is created once at app start.

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<service android:name=".FlightService" android:foregroundServiceType="location" android:exported="false" />
```

```kotlin
class FlightService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = NotificationCompat.Builder(this, "flight")
            .setSmallIcon(R.drawable.ic_flight).setContentTitle("In flight")
            .setContentText("Your position is shared with the SafeSky Network").setOngoing(true).build()
        ServiceCompat.startForeground(this, 1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        // Start the location updates and the client here; stop both in onDestroy.
        return START_STICKY
    }
    override fun onBind(intent: Intent?) = null
}
```

```kotlin
private val network = Executors.newSingleThreadExecutor()
private val client = Client("ssn_test_...")
private val android = AndroidNetwork.attach(applicationContext, client)

fun onLocation(location: Location) = network.execute {
    if (Build.VERSION.SDK_INT < 34 || !location.hasMslAltitude()) return@execute   // or convert with a geoid model
    val result = client.sendPosition(Position(
        id = "my-aircraft-1",
        latitude = location.latitude,
        longitude = location.longitude,
        altitude = location.mslAltitudeMeters,
        groundSpeed = location.speed.toDouble(),
        course = location.bearing.toDouble(),
        aircraftType = "PARA_GLIDER",
        lastUpdate = location.time / 1000,
    ))
    // Hand result.traffic to the main thread to show it.
}
```

If your app uses coroutines, `withContext(Dispatchers.IO) { client.sendPosition(position) }` does the same; the library itself needs none.

## The traffic engine

Every app that flies keeps a picture of the traffic around it between two answers: the integration guide describes that store, and `TrafficEngine` (package `app.safesky.network.engine`) is one written for you. It is optional: the client alone stays for servers, devices and apps with a traffic pipeline of their own.

```kotlin
val client = Client("ssn_test_...")
val engine = TrafficEngine(client, TrafficEngineOptions(ownIds = setOf("my-aircraft-1")))
engine.setListener(object : TrafficEngineListener {
    override fun onTrafficUpdated(updated: List<String>, removed: List<String>) { /* redraw */ }
    override fun onLinkStateChanged(status: LinkStatus) { /* the badge the pilot sees */ }
})

// The position loop, off the main thread: the transport is yours, as with the client.
val result = engine.send(position, if (position.status == AIRBORNE) Transport.UDP else Transport.HTTPS)

// The drawing loop, once a second for example.
engine.tick()
for (a in engine.snapshot()) draw(a.item, a.state, a.ageSeconds, a.uncertaintyRadiusMetres)
for (v in engine.advisories()) drawArea(v.item, v.advisory)
```

What it does:

* **One store keyed by `id`**, merged from every answer: a reply to a position over UDP or HTTPS (`send`), a query around a point or in the box a map shows, at every zoom (`query`, `queryBox`), or items your own socket decoded (`merge`). An item replaces the stored one only when its `last_update` is newer, so a late part of a previous reply changes nothing.
* **Ageing and removal.** Each aircraft of `snapshot()` carries `ageSeconds` (from `last_update`, the time of the fix), `state` (`CURRENT` under 30 s, `STALE` from 30 to 45 s), `uncertaintyRadiusMetres` (0 while current and on the ground, ground speed times age while stale) and `seenAt`. Past 45 s an aircraft leaves the picture, and `tick()` removes it and returns its id. `aircraft(id)` gives one, for a tap.
* **Advisories apart**, in `advisories()`, with their `advisory` object when an answer carried one, removed 60 s after the last answer that held them. A UDP reply that carries the radius only updates the radius and keeps the remarks and area of the last HTTPS answer; a reply without an `advisory` keeps the stored one.
* **Your own aircraft never in it.** `ownIds` are passed as `ids` to every query, and an item carrying one of them is never stored.
* **Callbacks**, through `TrafficEngineListener`: `onTrafficUpdated` and `onAdvisoriesUpdated` with the ids stored and removed, once per merge or tick that changed something; `onLinkStateChanged` with the client's `LinkStatus`; `onNoReply` when a UDP send came back unanswered. They run on the thread of the call that caused them, outside the engine's lock: hand the values to the main thread yourself.

What stays yours: the engine never chooses the transport, never switches to HTTPS in the air, never resends a position, never publishes on its own, never extrapolates, never draws and never decides the status of your aircraft. It has no thread and no timer: your position loop calls `send` at your cadence, your drawing loop calls `tick` and `snapshot`. Every method is synchronised, so the two loops may call it from two threads. The engine registers itself as the link observer of the client: listen to the link through the engine, not `setLinkObserver`. `close()` empties it and removes that observer; the client stays yours to close. `TrafficEngineOptions` sets `staleAfterSeconds` (30), `removeAfterSeconds` (45), `advisoryRemoveAfterSeconds` (60), `ownIds` and the `clock`.

## Your own socket

If your app already keeps its own UDP socket, or you would rather write the socket handling yourself, use `Datagrams`: it builds the signed datagram of a position and reads the replies, exactly as the client does, so you never write the SS-HMAC signing or the layouts yourself. It is tested against the shared test vectors in both layouts.

```kotlin
val datagrams = Datagrams(apiKey)                          // UdpLayout.BINARY by default, UdpLayout.TEXT to read them
val address = datagrams.addresses.udp                      // the sandbox for ssn_test_, production for ssn_live_
val socket = DatagramSocket()
val target = InetSocketAddress(address.host, address.port)

val bytes = datagrams.encode(position)                     // stamps lastUpdate when empty, checks the position
socket.send(DatagramPacket(bytes, bytes.size, target))

val buffer = ByteArray(65535)
val packet = DatagramPacket(buffer, buffer.size)
socket.soTimeout = 1500
socket.receive(packet)                                     // on the same socket the position left from
val reply = try { datagrams.decode(packet.data.copyOf(packet.length)) } catch (e: IllegalArgumentException) { null }
reply?.refusal?.let { log("refused: ${it.reason} ${it.field}") }
reply?.traffic?.let { show(it) }                           // part reply.index of reply.total
```

`encode` throws `IllegalArgumentException` for a position the library can tell is wrong; `decode` throws it for a datagram that is not a reply of the API, which you ignore. The traffic around a position can come in several datagrams: `index` and `total` (both from 1) say which part each one is. `traffic` holds every item of the datagram, advisories among them (`isAdvisory`), each with its `advisory` radius when the reply carries it.

What you then do yourself, and what `Client` (with the Android library) does for you, after the SafeSky app:

* **One position per second at most per aircraft**, and never a queue: a newer position replaces one not yet sent.
* **Read the replies on the socket you sent from.** A reply is the only proof the link works.
* **Rebind after five seconds without a reply**: close the socket, resolve the host again, open a new one on a new local port. Space the next rebinds 5, 10, 20, then 30 seconds apart until a reply comes back, and rebind at once when the network changes or the socket is dead.
* **Follow the network.** On Android, watch the default network, and bind the socket to the cellular network when the phone is on the Wi-Fi of a traffic receiver that has no internet.
* **No fallback to HTTPS in the air.**

The rules are in the API specification (section 4.8) and on the documentation pages UDP and Authentication. Prefer `Client` unless your app already has that layer.

## Reference

### `Client(apiKey, ...)`

| Option | Default | Meaning |
| --- | --- | --- |
| `transport` | `Transport.UDP` | `Transport.UDP` or `Transport.HTTPS`, used by `sendPosition` |
| `udpLayout` | `UdpLayout.BINARY` | `UdpLayout.BINARY` (smallest) or `UdpLayout.TEXT` (readable) |
| `baseUrl` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udpAddress` | from the key | UDP address, `UdpAddress(host, port)` |
| `timeout` | `10.0` | Seconds to wait for an HTTPS answer |
| `udpReplyTimeout` | `1.5` | Seconds to wait for the UDP replies |
| `maxRetries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `minInterval` | `1.0` | Seconds between two positions of the same aircraft |
| `linkSupervision` | `LinkSupervisionOptions()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

The options are named parameters in Kotlin. From Java, the constructor takes them in this order.

### Calls

* `sendPosition(position, transport = null, radius = null, altitudeDelta = null)` returns a `SendResult`: `accepted` (`true`, or `null` when no UDP answer came back), `traffic` (the aircraft around the position, nearest first), `advisories` (the advisories around it, nearest first, empty when there is none), `transport`, `skipped` when the library did not send because the same aircraft was sent less than `minInterval` ago or a newer position replaced this one (`traffic` and `advisories` then repeat the last ones received), and `link`, the `LinkStatus` after a UDP send (`null` over HTTPS). An advisory announces an activity in an area (most often a drone operation) rather than an aircraft in flight: a traffic item whose `transponderType` is `ADVISORY`, with its centre as position and its maximum altitude as altitude. Over HTTPS it also carries an `Advisory` (`advisory`): `radius` in metres from the centre (a circle of this radius always holds the whole area), `remarks` and `area`, the outline as a GeoJSON geometry object (`type` and `coordinates`, as a `Map`), absent for an area around a point. Over UDP the reply carries the advisory with an `Advisory` that holds its `radius` only, when the reply carries it (never `remarks` or `area`), and `advisory` is `null` otherwise. Whichever way the answer came, `traffic` never holds an advisory.
* `linkStatus` is the current `LinkStatus`; `setLinkObserver(observer)` registers a `LinkObserver` (state changes and offline warnings); `notifyNetworkChanged(networkId = null)` tells the client the network changed, so the next send rebinds first; with `networkId`, a value that identifies the network reported, the same network reported again is ignored.
* `setUdpTransportFactory(factory)` replaces how the client opens its UDP socket, with a `UdpTransport` of your own (`open`, `send`, `receive`, `drain`, `close`; throw a `UdpTransportFailure.DeadSocket` from `send` when the socket can never work again). The Android library uses it; an app on the default route needs nothing here. `DatagramTransport` is the default one.
* `AndroidNetwork.attach(context, client, options)` (Android library) attaches the client to the network of the phone and returns a `Closeable`; `AndroidNetworkOptions(watchNetwork = true, cellularWhenDefaultRouteHasNoInternet = true, cellularWait = 1.5)`.
* `sendPositions(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `BatchResult`: `acceptedCount` and `refused`, each refused position with its `index`, `id`, `reason`, `field` and `message`. One refused position never fails the others.
* `getTraffic(latitude, longitude, radius = null, altitudeMin = null, altitudeMax = null, ids = null)` and `getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, ...)` return a `TrafficResult`: `traffic` (aircraft only), `advisories` (the advisories around the point or in the box, with their `advisory`) and the `limits` the API applied. `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `health()` returns the public health answer of the API.
* `close()` closes the UDP socket. `Client` is `Closeable`, so `use { }` closes it for you.

One client may be shared by several threads: the UDP sends go one at a time.

### `Position`

| Field | Required | Unit |
| --- | --- | --- |
| `id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `latitude`, `longitude` | Yes | Decimal degrees |
| `altitude` | Yes | Metres above mean sea level (AMSL) |
| `groundSpeed` | Yes | Metres per second |
| `course` | Yes | Degrees, true |
| `aircraftType` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` |
| `status` | No, `AIRBORNE` | `AIRBORNE` or `GROUNDED` |
| `lastUpdate` | No, now | Time of the fix, seconds since the epoch, UTC |
| `verticalRate` | No | Metres per second |
| `callSign` | No | Text shown to others |
| `rfIds` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `accuracy`, `altitudeAccuracy` | No | Metres |

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### Errors

All errors are unchecked and extend `SafeSkyNetworkException`.

* `RefusedException`: the API refused the message. `reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `field` names the field, `refusal.message` explains it.
* `RateLimitedException`: still limited after waiting as asked. `retryAfter` is in seconds.
* `TransportException`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air".

A `key_revoked` refusal over UDP also sets the link state to `KEY_REVOKED`, so an app can tell a revoked key from a lost link.

A position the API could never accept (an unknown aircraft type, an `id` with spaces, a latitude out of range) throws `IllegalArgumentException` before anything is sent.

If the certificate of the API cannot be verified, the trust store of your Java runtime lacks the authority that signed it: update the Java runtime (old Java 8 builds miss recent root certificates) or, behind a company proxy that inspects TLS, import the proxy's certificate in the trust store. The error message says the same.

## Tests

```
gradle test
```

The tests include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. They run against local stand ins of the API and never reach the SafeSky Network. The link scenarios of the README at the root of the repository run in `LinkTest` against a fake transport and a fake clock (`link_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send on the JVM never blocks. The traffic engine scenarios E1 to E10 run in `TrafficEngineTest` against a fake client and a fake clock.

With the Android SDK on the machine (`ANDROID_HOME`), the same command also runs the tests of the Android library (`android/`): the Android scenarios A1 to A4 of the README at the root of the repository, on the JVM, against a fake of the system's routes. Without it, the Android library is left out of the build and the core builds alone.

The device check, `gradle :android:connectedDebugAndroidTest`, runs five instrumented tests (D1 to D5 in `android/src/androidTest`) on a phone or an emulator attached with `adb`: the real `ConnectivityManager` answers, the callbacks register and unregister, a socket opens and sends on the route the system gives, a position goes through an attached client to a local stand in of the API. Nothing reaches the SafeSky Network. On a phone with a SIM joined to a Wi-Fi without internet, the logcat tag `SafeSkyDeviceCheck` shows the socket bound to the cellular route.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
