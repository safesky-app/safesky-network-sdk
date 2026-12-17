# SafeSky Network API for Dart and Flutter

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It needs Dart 3.0 or later and nothing else: no package is added to your app. It runs on the Dart VM and in Flutter apps on Android, iOS, macOS, Windows and Linux.

## Install

```
dart pub add safesky_network
```

In a Flutter app, `flutter pub add safesky_network`.

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```dart
import 'package:safesky_network/safesky_network.dart';

Future<void> main() async {
  final client = SafeSkyNetworkClient('ssn_test_...');
  try {
    final result = await client.sendPosition(const Position(
      id: 'my-aircraft-1', // your own identifier for this aircraft, never a name or an email
      latitude: 50.6943,
      longitude: 4.3907,
      altitude: 450, // metres AMSL (above mean sea level)
      groundSpeed: 42, // metres per second
      course: 270, // degrees, true
      aircraftType: 'MOTORPLANE',
    ));
    for (final aircraft in result.traffic) {
      print('${aircraft.id} ${aircraft.aircraftType} ${aircraft.distance} m');
    }
  } finally {
    client.close();
  }
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

## Fly a demo circuit

```
export SAFESKY_NETWORK_KEY=ssn_test_...
dart run example/demo_circuit.dart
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
| No answer | Not an error: `accepted` is `null` and the next position follows | Retried, then `TransportException` |

```dart
final client = SafeSkyNetworkClient(key);                                // UDP, binary layout
final client = SafeSkyNetworkClient(key, udpLayout: UdpLayout.text);     // UDP, readable layout, for debugging
final client = SafeSkyNetworkClient(key, transport: Transport.https);    // HTTPS for every sendPosition
await client.sendPosition(position, transport: Transport.https, radius: 10000);   // one call over HTTPS
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the phone stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `sendPosition` completes within the reply wait with `accepted == null`, and the next position follows. Offline errors (no route, no network, no resolver, a datagram the OS does not take) are counted, not thrown. Only a refusal by the API, or an error that is not a network condition, throws.
* **Tell the client when the network changes.** Call `notifyNetworkChanged(network: ...)` from your connectivity plugin's stream (`connectivity_plus` in Flutter) when a network is there, with a value that names what was reported: the next send rebinds first, whatever the backoff, and the same network reported again is ignored. Without it the client still recovers, five seconds of silence later. The Flutter section below has the code.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older completes with `skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```dart
final result = await client.sendPosition(position);
switch (result.link?.state) {
  case LinkState.connected:
    showSafeSky(online: true);
  case LinkState.degraded || LinkState.lost || LinkState.connecting:
    showSafeSky(online: false);   // the client is recovering
  case LinkState.keyRevoked:
    askToReplaceTheKey();         // the link works, the key does not
  case null:
    break;                        // an HTTPS send
}

client.setLinkObserver(LinkObserver(
  stateChanged: (state) => badge.value = state,
  warning: (message) => log.warning(message),   // at most one per 30 s
));
```

`LinkState` is `connecting` (no reply yet), `connected`, `degraded` (unanswered sends, under five seconds of silence), `lost` (five seconds without a reply, recovering) or `keyRevoked`. `LinkStatus` adds `unansweredSends`, `rebinds` since the last reply and `sinceLastReply`. The parameters are those of the API specification (section 4.8) and can be changed with `linkSupervision` at creation; keep the defaults unless you have a reason.

Socket errors are classified as the specification asks, from their text and the errno codes that are the same on every platform: offline (`Network is unreachable`, `Network is down`, `No route to host`, `Host is down`, `Cannot assign requested address`, `Connection refused`, `Connection reset`, `Operation not permitted`, timeouts, a failed host lookup) is quiet and counted; dead socket (`Bad file descriptor`, `Socket has been closed`, `Not connected`, `Broken pipe`) is replaced at once; anything else throws `TransportException`.

## Reference

Every call returns a `Future`. Call `close()` when you are done, to release the UDP socket and the HTTPS connections.

### `SafeSkyNetworkClient(apiKey, {options})`

| Option | Default | Meaning |
| --- | --- | --- |
| `transport` | `Transport.udp` | `Transport.udp` or `Transport.https`, used by `sendPosition` |
| `udpLayout` | `UdpLayout.binary` | `UdpLayout.binary` (smallest) or `UdpLayout.text` (readable) |
| `baseUrl` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udpAddress` | from the key | UDP address, for example `UdpAddress('localhost', 52100)` |
| `timeout` | 10 seconds | How long to wait for an HTTPS answer, a `Duration` |
| `udpReplyTimeout` | 1.5 seconds | How long to wait for the UDP replies, a `Duration` |
| `maxRetries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `minInterval` | 1 second | Time between two positions of the same aircraft, a `Duration` |
| `linkSupervision` | `LinkSupervisionOptions()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

### Calls

* `sendPosition(position, {transport, radius, altitudeDelta})` returns a `SendResult`: `accepted` (`true`, or `null` when no UDP answer came back), `traffic`, `transport`, `skipped` when the library did not send because the same aircraft was sent less than `minInterval` ago or a newer position replaced this one (`traffic` and `advisories` then repeat the last ones received), and `link`, the `LinkStatus` after a UDP send (`null` over HTTPS). `traffic` holds the aircraft around the position and `advisories` the advisories, over both transports (see below).
* `linkStatus` is the current `LinkStatus`; `setLinkObserver(observer)` registers a `LinkObserver` (state changes and offline warnings); `notifyNetworkChanged({network})` tells the client the network changed, so the next send rebinds first; with `network`, a value that identifies the network reported, the same network reported again is ignored.
* `sendPositions(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `BatchResult`: `acceptedCount` and `refused`, each refused position with its `index`, `id`, `reason`, `field` and `message`. One refused position never fails the others.
* `getTraffic(latitude, longitude, {radius, altitudeMin, altitudeMax, ids})` and `getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, {altitudeMin, altitudeMax, ids})` return a `TrafficResult`: `traffic`, `advisories` and the `limits` the API applied. `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `health()` returns the public health answer of the API.

Each `TrafficItem` of `traffic` has `id`, `latitude`, `longitude`, `altitude`, `lastUpdate`, `groundSpeed`, `course`, `aircraftType`, `status`, `verticalRate`, `callSign`, `transponderType` and `distance` (metres from the point you asked about, `null` for a box). `id` is the identifier the SafeSky Network shows, never the sender's own `id`.

`advisories` holds the advisories around you, apart from the aircraft: an advisory announces an activity in an area, most often a drone operation, rather than an aircraft in flight. It is a `TrafficItem` too, with `transponderType` `ADVISORY` (`isAdvisory`), its position at the centre of the area and `altitude` the maximum altitude of the activity. Over HTTPS it also carries `advisory`, an `Advisory` with `radius` (metres from the centre, a circle that always holds the whole area), `remarks` (free text from the operator, when given) and `area` (the outline as a GeoJSON geometry object, a plain `Map`, when the operator declared one). Over UDP its `advisory` holds the `radius` only, when the reply carries it (never `remarks` or `area`), and is `null` otherwise: for the outline, keep the one your map received over HTTPS on the ground, and in the air never call `getTraffic` for it, since an airborne app sends nothing over HTTPS. Whatever the transport and the age of the server, `traffic` never contains an advisory and `advisories` never contains an aircraft.

### `Position`

| Field | Required | Unit |
| --- | --- | --- |
| `id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `latitude`, `longitude` | Yes | Decimal degrees |
| `altitude` | Yes | Metres above mean sea level (AMSL) |
| `groundSpeed` | Yes | Metres per second |
| `course` | Yes | Degrees, true |
| `aircraftType` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` |
| `status` | No, `AIRBORNE` | `AIRBORNE` or `GROUNDED` (the constants `airborne` and `grounded`) |
| `lastUpdate` | No, now | Time of the fix, seconds since the epoch, UTC |
| `verticalRate` | No | Metres per second |
| `callSign` | No | Text shown to others |
| `rfIds` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `accuracy`, `altitudeAccuracy` | No | Metres |

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### Errors

* `RefusedException`: the API refused the message. `reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `field` names the field, `message` explains it.
* `RateLimitedException`: still limited after waiting as asked. `retryAfter` is a `Duration`.
* `TransportException`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air". A `key_revoked` refusal over UDP also sets the link state to `keyRevoked`, so an app can tell a revoked key from a lost link.
* `ArgumentError`: a position the library can tell is wrong before sending it (an `id` too long, a type the API does not take from a client, a value that does not fit the binary layout). Nothing is sent.

The three exceptions of the library extend `SafeSkyNetworkException`.

If the certificate of the API cannot be verified, the error says so and is not retried. Check the date and time of the device first. A network that inspects TLS (a company proxy, some public hotspots) replaces the certificate: trust its certificate with a `SecurityContext` or use another network.

## Flutter

The client works in Flutter apps on Android, iOS, macOS, Windows and Linux. It does not work in Flutter web: a browser offers no UDP, and a signing secret has no safe place in a page anyone can read. A web app asks its own server, which holds the key and calls the API.

Altitude needs care on a phone, because the location plugins pass on what the platform gives:

* **Android**: `Location.getAltitude()` is the height above the WGS 84 ellipsoid, available since the first versions, not the altitude AMSL (above mean sea level) the API wants. The altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true, through a plugin that exposes it or a small platform channel. On older versions, compute it yourself from the ellipsoid height and a geoid model.
* **iOS**: `CLLocation.altitude` is already AMSL and can be sent as it is (`ellipsoidalAltitude` is the other one).

A release build on Android needs the `android.permission.INTERNET` permission in `AndroidManifest.xml`, and a macOS app needs the `com.apple.security.network.client` entitlement. Create one client for the whole app and close it when the app no longer sends.

### The network, from Flutter

The client cannot listen to the platform itself from Dart. Forward the connectivity stream to it, with a value that names what was reported, and only when a network is there: a lost network is not a signal, since a rebind without a route cannot help, and the next network's report will bring it forward.

```dart
final subscription = Connectivity().onConnectivityChanged.listen((results) {
  final online = results.where((r) => r != ConnectivityResult.none).toList();
  if (online.isEmpty) return;
  client.notifyNetworkChanged(network: online.map((r) => r.name).join(','));
});
// ... the flight ...
await subscription.cancel();
```

The same network reported again changes nothing (the client ignores a repeat of the last value), so a stream that fires at every change of capabilities does not rebind a working socket. The first event right after start is ignored too (the startup grace of three seconds), as the SafeSky app does with the same stream.

### What stays yours

The client keeps the UDP link alive the way the SafeSky app does. These four things no library can do for an app, and the SafeSky app does them itself:

1. **Keep the app alive in flight.** On Android, run a foreground service of type `location` from take off to landing (the `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_LOCATION` permissions, a notification the pilot sees). Without it Android stops the network of a backgrounded app within minutes, and no socket logic can get around that. On iOS, enable the location background mode. A plugin that runs the Android service (such as `flutter_foreground_task`) and the iOS background mode in Info.plist, with `allowsBackgroundLocationUpdates` through your location plugin, do this; the client needs nothing more. Dart cannot see the platform state, so the Dart client gives no background warning; the Kotlin and Swift clients do.
2. **Keep sending.** The client recovers at the pace of your sends: it rebinds when a send goes unanswered, never from a timer. Send a position at every fix while airborne, about once a second, and recovery follows.
3. **Show the state to the pilot.** Read `LinkState` from each result or from a `LinkObserver` and show a small badge: connected, lost, or key refused. A pilot who knows the link is lost looks out more.
4. **A receiver's Wi-Fi on Android.** A phone joined to the Wi-Fi of a traffic receiver has a default route without internet, and Android does not fall back to cellular on its own. Dart cannot bind a socket to a network of its own choosing, so an app that must stay on such a Wi-Fi in flight needs platform code for it today, as the SafeSky app has (the Android library of the Kotlin client, `safesky-network-android`, does it for Kotlin apps). On iOS the system falls back to cellular itself.

Tips: one client for the whole app, created when the flight starts and closed when it ends; call it from an isolate or with `await`, never in a build method; test the recovery once by switching airplane mode on and off during a sandbox flight and watch the state go lost, then connected.

## Tests

```
dart pub get
dart test
```

The tests include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. They read the file from the folder next to this library, and run the client against local stand ins that verify signatures as the API does. The link scenarios of the README at the root of the repository run in `test/link_test.dart` against a fake transport and a fake clock (`link_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send in dart:io never blocks (a send the OS does not take returns 0 and counts as offline). The only dependency of the tests is `package:test`.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
