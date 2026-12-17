# SafeSky Network API for Java

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It needs Java 11 or later and nothing else: no dependency beyond the JDK.

## Install

With Maven:

```xml
<dependency>
  <groupId>app.safesky</groupId>
  <artifactId>safesky-network-java</artifactId>
  <version>0.3.0</version>
</dependency>
```

With Gradle:

```kotlin
implementation("app.safesky:safesky-network-java:0.3.0")
```

To build it yourself, run `mvn install` in this folder: the library then comes from your local Maven repository.

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```java
import app.safesky.network.*;

try (SafeSkyNetworkClient client = SafeSkyNetworkClient.builder("ssn_test_...").build()) {
    SendResult result = client.sendPosition(Position.builder()
            .id("my-aircraft-1")        // your own identifier for this aircraft, never a name or an email
            .latitude(50.6943)
            .longitude(4.3907)
            .altitude(450)              // metres AMSL (above mean sea level)
            .groundSpeed(42)            // metres per second
            .course(270)                // degrees, true
            .aircraftType(AircraftType.MOTORPLANE)
            .build());
    for (TrafficItem aircraft : result.traffic()) {
        System.out.println(aircraft.id() + " " + aircraft.aircraftType() + " " + aircraft.distance() + " m");
    }
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

The client is `AutoCloseable` and safe to share between threads: keep one per key for the life of your app.

## Fly a demo circuit

```
mvn -q package -DskipTests
export SAFESKY_NETWORK_KEY=ssn_test_...
java -cp target/classes examples/DemoCircuit.java
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `sendPosition` | `sendPosition`, `sendPositions`, `getTraffic`, `getTrafficInBox` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `accepted()` is `null` and the next position follows | Retried, then `TransportException` |

```java
SafeSkyNetworkClient.builder(key).build();                               // UDP, binary layout
SafeSkyNetworkClient.builder(key).udpLayout(UdpLayout.TEXT).build();     // UDP, readable layout, for debugging
SafeSkyNetworkClient.builder(key).transport(Transport.HTTPS).build();    // HTTPS for every sendPosition
client.sendPosition(position, Transport.HTTPS, 10000, null);             // one call over HTTPS, radius 10 km
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `sendPosition` returns within the reply wait with `accepted()` set to `null`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not thrown. Only a refusal by the API, or an error that is not a network condition, throws.
* **Tell the client when the network changes.** Call `notifyNetworkChanged(networkId)` when your platform reports a new network: the next send rebinds first, whatever the backoff. `networkId` identifies the network your platform reported (for example its handle and its transport, such as `"100:cellular"`): the same network reported again is ignored, so a platform that repeats its signal (Android does at every change of capabilities) never rebinds a working socket. `notifyNetworkChanged()` without an identity counts every call. Without either, the client still recovers, five seconds of silence later.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older returns `skipped()`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```java
SendResult result = client.sendPosition(position);
LinkStatus link = result.link();                       // null over HTTPS
if (link != null) {
    switch (link.state()) {
        case CONNECTED -> showSafeSky(true);
        case KEY_REVOKED -> askToReplaceTheKey();      // the link works, the key does not
        default -> showSafeSky(false);                 // connecting, degraded or lost: the client is recovering
    }
}

client.setLinkObserver(new LinkObserver() {
    @Override public void stateChanged(LinkState state) { badge.update(state); }
    @Override public void warning(String message) { log.warn(message); }   // at most one per 30 s
});
```

`LinkState` is `CONNECTING` (no reply yet), `CONNECTED`, `DEGRADED` (unanswered sends, under five seconds of silence), `LOST` (five seconds without a reply, recovering) or `KEY_REVOKED`. `LinkStatus` adds `unansweredSends()`, `rebinds()` since the last reply and `sinceLastReply()`. The parameters are those of the API specification (section 4.8) and can be changed with `linkSupervision(LinkSupervisionOptions)` on the builder; keep the defaults unless you have a reason.

The JVM gives no errno, so the text of the exception decides the class, as the specification asks: offline (`Network is unreachable`, `ENETUNREACH`, `ENETDOWN`, `No route to host`, `Host is down`, `Cannot assign requested address`, `Connection refused`, `Connection reset`, `Operation not permitted` and `EPERM`, timeouts, `UnknownHostException`, `PortUnreachableException`) is quiet and counted; dead socket (`Socket is closed`, `Bad file descriptor`, `EBADF`, `ENOTCONN`, `EPIPE`) is replaced at once; anything else throws `TransportException`. The offline warnings also go to the `app.safesky.network` logger.

## Reference

### `SafeSkyNetworkClient.builder(apiKey)`

| Option | Default | Meaning |
| --- | --- | --- |
| `transport(Transport)` | `UDP` | `UDP` or `HTTPS`, used by `sendPosition` |
| `udpLayout(UdpLayout)` | `BINARY` | `BINARY` (smallest) or `TEXT` (readable) |
| `baseUrl(String)` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udpAddress(String, int)` | from the key | UDP host and port |
| `timeout(Duration)` | 10 seconds | Time to wait for an HTTPS answer |
| `udpReplyTimeout(Duration)` | 1.5 seconds | Time to wait for the UDP replies |
| `maxRetries(int)` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `minInterval(Duration)` | 1 second | Time between two positions of the same aircraft |
| `linkSupervision(LinkSupervisionOptions)` | `LinkSupervisionOptions.defaults()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

`build()` refuses a key that starts with neither `ssn_test_` nor `ssn_live_` with an `IllegalArgumentException`.

### Calls

* `sendPosition(position)`, `sendPosition(position, transport)` and `sendPosition(position, transport, radius, altitudeDelta)` return a `SendResult`: `accepted()` (`true`, or `null` when no UDP answer came back), `traffic()` (the aircraft around the position, nearest first), `advisories()` (the advisories around it, nearest first, empty when there is none), `transport()`, `skipped()` when the library did not send because the same aircraft was sent less than `minInterval` ago or a newer position replaced this one (`traffic()` and `advisories()` then repeat the last ones received), and `link()`, the `LinkStatus` after a UDP send (`null` over HTTPS). An advisory announces an activity in an area (most often a drone operation) rather than an aircraft in flight: a traffic item whose `transponderType()` is `ADVISORY`, with its centre as position and its maximum altitude as altitude. Over HTTPS it also carries an `Advisory` (`advisory()`): `radius()` in metres from the centre (a circle of this radius always holds the whole area), `remarks()` and `area()`, the outline as a GeoJSON geometry object (`type` and `coordinates`, as a `Map`), absent for an area around a point. Over UDP the reply carries the advisory with an `Advisory` that holds its `radius()` only, when the reply carries it (never `remarks()` or `area()`), and `advisory()` is `null` otherwise. Whichever way the answer came, `traffic()` never holds an advisory. A `null` transport, radius or altitude delta keeps the default.
* `linkStatus()` is the current `LinkStatus`; `setLinkObserver(observer)` registers a `LinkObserver` (state changes and offline warnings); `notifyNetworkChanged()` and `notifyNetworkChanged(networkId)` tell the client the network changed, so the next send rebinds first (with `networkId`, the same network reported again is ignored).
* `sendPositions(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `BatchResult`: `acceptedCount()` and `refused()`, each refused position with its `index()`, `id()`, `reason()`, `field()` and `message()`. One refused position never fails the others.
* `getTraffic(latitude, longitude)`, `getTraffic(latitude, longitude, radius)`, `getTraffic(latitude, longitude, radius, altitudeMin, altitudeMax)`, `getTraffic(latitude, longitude, radius, altitudeMin, altitudeMax, ids)` and `getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude)` (also with `altitudeMin, altitudeMax` and with `altitudeMin, altitudeMax, ids`) return a `TrafficResult`: `traffic()` (aircraft only), `advisories()` (the advisories around the point or in the box, with their `advisory()`) and the `limits()` the API applied. `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing. A `List<String>`; `null` or an empty list sends nothing, more than 50 ids or an id that is not 1 to 20 printable ASCII characters without spaces or commas throws an `IllegalArgumentException` before anything is sent.
* `health()` returns the public health answer of the API as a `Map`.
* `close()` releases the UDP socket.

Optional values are `null` when absent, in what you give and in what you receive.

### `Position.builder()`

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

`build()` checks the position before anything is sent (identifier, ranges, a type a client may send, at most 3 `rfIds`, ASCII call sign) and throws an `IllegalArgumentException` that names the field. A `Position` is immutable; `toBuilder()` makes a changed copy.

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### Errors

The exceptions are unchecked, because a refusal or an unreachable API is rarely something each call site can recover from: an integration usually handles them in one place, logs the refusal and sends the next position at the usual interval. All of them extend `SafeSkyNetworkException`.

* `RefusedException`: the API refused the message. `reason()` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `field()` names the field, `refusal().message()` explains it.
* `RateLimitedException`, a kind of `RefusedException`: still limited after waiting as asked. `retryAfter()` is in seconds.
* `TransportException`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air".

A `key_revoked` refusal over UDP also sets the link state to `KEY_REVOKED`, so an app can tell a revoked key from a lost link.

If the certificate of the API cannot be verified, the message of the `TransportException` says so. Your Java does not trust the issuer of the certificate: use a current JDK, check the trust store given with `-Djavax.net.ssl.trustStore`, and when a proxy or an antivirus inspects HTTPS, import its certificate into the trust store with `keytool`.

## Tests

```
mvn test
```

The tests include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. The other tests run the client against local stand ins that verify signatures the way the API does. The link scenarios of the README at the root of the repository run in `LinkTest` against a fake transport and a fake clock (`link_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send on the JVM never blocks.

`examples/LiveCheck.java` runs the same calls against the sandbox with your key: `java -cp target/classes examples/LiveCheck.java ssn_test_...`.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
