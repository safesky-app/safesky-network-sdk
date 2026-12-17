# SafeSky Network API for Node.js

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It is for servers, gateways and tools that run in Node.js. Never ship a key in browser code: anyone who opens the page can read it. Sign on your server instead.

It needs Node.js 18 or later and nothing else. It ships its TypeScript declarations.

## Install

```
npm install @safesky/network
```

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```js
import { SafeSkyNetworkClient } from '@safesky/network';

const client = new SafeSkyNetworkClient('ssn_test_...');
try {
  const result = await client.sendPosition({
    id: 'my-aircraft-1',        // your own identifier for this aircraft, never a name or an email
    latitude: 50.6943,
    longitude: 4.3907,
    altitude: 450,              // metres AMSL (above mean sea level)
    groundSpeed: 42,            // metres per second
    course: 270,                // degrees, true
    aircraftType: 'MOTORPLANE',
  });
  for (const aircraft of result.traffic) {
    console.log(aircraft.id, aircraft.aircraftType, aircraft.distance, 'm');
  }
} finally {
  await client.close();
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

Keep the key out of your code: read it from the environment (`process.env.SAFESKY_NETWORK_KEY`) or from your secret store.

## Fly a demo circuit

```
export SAFESKY_NETWORK_KEY=ssn_test_...
node examples/demo-circuit.mjs
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`, and `--base-url` to fly against the Developer Portal running on your computer (`--base-url http://127.0.0.1:8787`, over HTTPS), with `--warp 30` to fly the flight in about 36 seconds once Fast flights is on in the portal's debug box.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `sendPosition` | `sendPosition`, `sendPositions`, `getTraffic`, `getTrafficInBox` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `accepted` is `null` and the next position follows | Retried, then `TransportError` |

```js
new SafeSkyNetworkClient(key);                          // UDP, binary layout
new SafeSkyNetworkClient(key, { udpLayout: 'text' });   // UDP, readable layout, for debugging
new SafeSkyNetworkClient(key, { transport: 'https' });  // HTTPS for every sendPosition
await client.sendPosition(position, { transport: 'https', radius: 10000 });   // one call over HTTPS
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `sendPosition` resolves within the reply wait with `accepted` set to `null`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not thrown. Only a refusal by the API, or an error that is not a network condition, rejects.
* **Tell the client when the network changes.** Call `notifyNetworkChanged()` when your platform reports a new network: the next send rebinds first, whatever the backoff. Without it the client still recovers, five seconds of silence later. Pass the identity of the network your platform reported, `notifyNetworkChanged('100:cellular')`, and the same network reported again is ignored, so a platform that repeats its signal never rebinds a working socket. Without an identity every call counts.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older resolves with `skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```js
import { LinkState } from '@safesky/network';

const result = await client.sendPosition(position);
switch (result.link?.state) {                 // undefined over HTTPS
  case LinkState.CONNECTED: showSafeSky({ online: true }); break;
  case LinkState.KEY_REVOKED: askToReplaceTheKey(); break;   // the link works, the key does not
  default: showSafeSky({ online: false });    // connecting, degraded or lost: the client is recovering
}

client.setLinkObserver({
  stateChanged: (state) => badge.update(state),
  warning: (message) => console.warn(message),   // at most one per 30 s
});
```

`LinkState` is `'connecting'` (no reply yet), `'connected'`, `'degraded'` (unanswered sends, under five seconds of silence), `'lost'` (five seconds without a reply, recovering) or `'key_revoked'`. The `link` of a result adds `unansweredSends`, `rebinds` since the last reply and `secondsSinceLastReply`. The parameters are those of the API specification (section 4.8) and can be changed with `linkSupervision` at creation; keep the defaults unless you have a reason.

Socket errors are classified by their Node code as the specification asks: offline (`ENETUNREACH`, `ENETDOWN`, `EHOSTUNREACH`, `EHOSTDOWN`, `EADDRNOTAVAIL`, `ECONNREFUSED`, `ECONNRESET`, `EPERM`, `ETIMEDOUT`, `EAGAIN`, `ENOTFOUND` and the other resolver failures) is quiet and counted; dead socket (`EBADF`, `ENOTCONN`, `EPIPE`, `ECANCELED`, `ENOTSOCK`, `ERR_SOCKET_DGRAM_NOT_RUNNING`) is replaced at once; anything else rejects with `TransportError`. `NODE_DEBUG=safesky-network` also prints the offline warnings.

## Reference

Every call returns a promise. Times are in seconds, distances and altitudes in metres.

### `new SafeSkyNetworkClient(apiKey, options)`

| Option | Default | Meaning |
| --- | --- | --- |
| `transport` | `'udp'` | `'udp'` or `'https'`, used by `sendPosition` |
| `udpLayout` | `'binary'` | `'binary'` (smallest) or `'text'` (readable) |
| `baseUrl` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udpAddress` | from the key | UDP address as `{ host, port }` |
| `timeout` | `10` | Seconds to wait for an HTTPS answer |
| `udpReplyTimeout` | `1.5` | Seconds to wait for the UDP replies |
| `maxRetries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `minInterval` | `1` | Seconds between two positions of the same aircraft |
| `linkSupervision` | `LINK_SUPERVISION_DEFAULTS` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s), as an object of seconds |

One client holds one UDP socket and sends one datagram at a time. Call `close()` when you are done. An idle client never keeps the process alive.

### Calls

* `sendPosition(position, { transport, radius, altitudeDelta })` returns `{ accepted, traffic, transport, skipped, link }`: `accepted` is `true`, or `null` when no UDP answer came back; `skipped` is `true` when the library did not send because the same aircraft was sent less than `minInterval` ago or a newer position replaced this one (`traffic` and `advisories` then repeat the last ones received); `link` is the state of the UDP link after the send (`null` over HTTPS). `traffic` holds the aircraft around the position and `advisories` the advisories, over both transports (see below).
* `linkStatus` is the current link status; `setLinkObserver({ stateChanged, warning })` registers the observer; `notifyNetworkChanged(network)` tells the client the network changed, so the next send rebinds first (`network` is optional; the same `network` reported again is ignored).
* `sendPositions(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns `{ acceptedCount, refused }`, each refused position with its `index`, `id`, `reason`, `field` and `message`. One refused position never fails the others.
* `getTraffic(latitude, longitude, radius, { altitudeMin, altitudeMax, ids })` and `getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, { altitudeMin, altitudeMax, ids })` return `{ traffic, advisories, limits }`: the aircraft, the advisories and the `limits` the API applied, as it sent them (for example `max_radius`). `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `health()` returns the public health answer of the API.
* `close()` closes the UDP socket and the HTTPS connections.

Each aircraft of `traffic` has `id`, `latitude`, `longitude`, `altitude`, `lastUpdate`, `groundSpeed`, `course`, `aircraftType`, `status`, `verticalRate`, `callSign`, `transponderType`, `distance` (metres from the point you asked about, `null` for a box) and `advisory` (`null` for an aircraft). A field the API did not send is `null`. `id` is the identifier the SafeSky Network shows, never the sender's own `id`.

`advisories` holds the advisories around you, apart from the aircraft: an advisory announces an activity in an area, most often a drone operation, rather than an aircraft in flight. It has the same fields, with `transponderType` `ADVISORY`, its position at the centre of the area and `altitude` the maximum altitude of the activity. Over HTTPS it also carries `advisory`: `radius` (metres from the centre, a circle that always holds the whole area), `remarks` (free text from the operator, when given) and `area` (the outline as a GeoJSON geometry object, when the operator declared one). Over UDP the datagram never carries the outline or the remarks; when it carries the radius, `advisory` holds the radius only (`remarks` and `area` are `null`), and otherwise `advisory` is `null`. Keep the outline your map received over HTTPS on the ground, and in the air never call `getTraffic` for it, since an airborne app sends nothing over HTTPS. Whatever the transport and the age of the server, `traffic` never contains an advisory and `advisories` never contains an aircraft (`isAdvisory(item)` tells them apart).

### Position

A position is a plain object.

| Field | Required | Unit |
| --- | --- | --- |
| `id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `latitude`, `longitude` | Yes | Decimal degrees |
| `altitude` | Yes | Metres above mean sea level (AMSL) |
| `groundSpeed` | Yes | Metres per second |
| `course` | Yes | Degrees, true |
| `aircraftType` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` |
| `status` | No, `AIRBORNE` | `AIRBORNE` or `GROUNDED` |
| `lastUpdate` | No, now | Time of the fix, whole seconds since the epoch, UTC |
| `verticalRate` | No | Metres per second |
| `callSign` | No | Text shown to others |
| `rfIds` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `accuracy`, `altitudeAccuracy` | No | Metres |

The library writes the API's own field names on the wire (`ground_speed`, `aircraft_type`, `last_update` and so on), and never changes the object you give it.

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

`lastUpdate` is in seconds, not milliseconds: `Math.floor(Date.now() / 1000)`, which the library uses when you leave it out.

### Errors

* `RefusedError`: the API refused the message. `reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `status` is the status code, `field` names the field, `refusal.message` explains it.
* `RateLimitedError`, a kind of `RefusedError`: still limited after waiting as asked. `retryAfter` is in seconds.
* `TransportError`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. `status` is set when the API kept answering 502, 503 or 504. Being offline over UDP is not an error: see "In the air". A `key_revoked` refusal over UDP also sets the link state to `'key_revoked'`, so an app can tell a revoked key from a lost link.
* All three extend `SafeSkyNetworkError`. A key without its prefix, or a position the API would refuse for its shape (an unknown or reserved aircraft type, an `id` with spaces, more than 3 `rfIds`), raises a `TypeError` before anything is sent.

```js
import { RefusedError } from '@safesky/network';

try {
  await client.sendPosition(position, { transport: 'https' });
} catch (error) {
  if (error instanceof RefusedError && error.reason === 'units') {
    console.error(`check ${error.field}: ${error.refusal.message}`);
  } else {
    throw error;
  }
}
```

If the certificate of the API cannot be verified, a proxy or an antivirus that inspects TLS usually sits in between. Give Node its root certificate with `NODE_EXTRA_CA_CERTS=/path/to/root.pem`, or run Node 22 or later with `--use-system-ca` to trust the certificates of the operating system. Never turn certificate checks off.

Set `NODE_DEBUG=safesky-network` to see what the library skips, drops and retries.

## Tests

```
npm test
```

or `node --test`, with nothing to install. The tests include the shared test vectors of the SafeSky Network API ([`test-vectors`](https://github.com/safesky-app/safesky-network-sdk/tree/main/test-vectors) in the repository of the libraries), which the API and every library pass, so they never disagree on a signature or a datagram. The [link scenarios](https://github.com/safesky-app/safesky-network-sdk#link-supervision) run in `test/link.test.js` against a fake transport and a fake clock (`link_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send in Node never blocks.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
