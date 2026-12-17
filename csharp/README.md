# SafeSky Network API for .NET

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It needs .NET 10 or later and nothing else: no package beyond the .NET base class library.

## Install

```
dotnet add package SafeSky.Network
```

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```csharp
using SafeSky.Network;

await using var client = new SafeSkyNetworkClient("ssn_test_...");
var result = await client.SendPositionAsync(new Position
{
    Id = "my-aircraft-1",       // your own identifier for this aircraft, never a name or an email
    Latitude = 50.6943,
    Longitude = 4.3907,
    Altitude = 450,             // metres AMSL (above mean sea level)
    GroundSpeed = 42,           // metres per second
    Course = 270,               // degrees, true
    AircraftType = AircraftTypes.Motorplane,
});
foreach (var aircraft in result.Traffic)
    Console.WriteLine($"{aircraft.Id} {aircraft.AircraftType} {aircraft.Distance} m");
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

## Fly a demo circuit

```
export SAFESKY_NETWORK_KEY=ssn_test_...
dotnet run --project examples/DemoCircuit
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) after `--` to reproduce one classic mistake and watch the check name it. Other options (after `--`): `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `SendPositionAsync` | `SendPositionAsync`, `SendPositionsAsync`, `GetTrafficAsync`, `GetTrafficInBoxAsync` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `Accepted` is `null` and the next position follows | Retried, then `TransportException` |

```csharp
var client = new SafeSkyNetworkClient(key);                                     // UDP, binary layout
client = new SafeSkyNetworkClient(key, new() { UdpLayout = UdpLayout.Text });   // UDP, readable layout, for debugging
client = new SafeSkyNetworkClient(key, new() { Transport = Transport.Https });  // HTTPS for every SendPositionAsync
await client.SendPositionAsync(position, Transport.Https, radius: 10000);       // one call over HTTPS
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `SendPositionAsync` completes within the reply wait with `Accepted` set to `null`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not thrown. Only a refusal by the API, or an error that is not a network condition, throws.
* **Tell the client when the network changes.** Call `NotifyNetworkChanged()` from `NetworkChange.NetworkAddressChanged` or your platform's connectivity events: the next send rebinds first, whatever the backoff. Without it the client still recovers, five seconds of silence later. When your platform tells which network it reports (its handle, its name or its transport), pass it: `NotifyNetworkChanged("100:cellular")`. The same network reported again is then ignored, so a platform that repeats its signal never rebinds a working socket. Without an identity every call counts.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older completes with `Skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```csharp
var result = await client.SendPositionAsync(position);
switch (result.Link?.State)                 // null over HTTPS
{
    case LinkState.Connected: ShowSafeSky(online: true); break;
    case LinkState.KeyRevoked: AskToReplaceTheKey(); break;   // the link works, the key does not
    case null: break;
    default: ShowSafeSky(online: false); break;   // connecting, degraded or lost: the client is recovering
}

client.SetLinkObserver(new LinkObserver
{
    StateChanged = state => badge.Update(state),
    Warning = message => logger.LogWarning(message),   // at most one per 30 s
});
```

`LinkState` is `Connecting` (no reply yet), `Connected`, `Degraded` (unanswered sends, under five seconds of silence), `Lost` (five seconds without a reply, recovering) or `KeyRevoked`. `LinkStatus` adds `UnansweredSends`, `Rebinds` since the last reply and `SinceLastReply`. The parameters are those of the API specification (section 4.8) and can be changed with `LinkSupervision` in the options; keep the defaults unless you have a reason.

Socket errors are classified by their `SocketError` as the specification asks: offline (`NetworkUnreachable`, `NetworkDown`, `HostUnreachable`, `HostDown`, `AddressNotAvailable`, `ConnectionRefused`, `ConnectionReset`, `TimedOut`, `TryAgain`, `HostNotFound` and the other resolver failures) is quiet and counted; dead socket (`NotSocket`, `OperationAborted`, `Shutdown`, `NotConnected`, a disposed socket) is replaced at once; anything else throws `TransportException`. The offline warnings also go to the `Log` option.

## Reference

### `new SafeSkyNetworkClient(apiKey, options)`

`SafeSkyNetworkClientOptions`, every property optional:

| Option | Default | Meaning |
| --- | --- | --- |
| `Transport` | `Transport.Udp` | `Udp` or `Https`, used by `SendPositionAsync` |
| `UdpLayout` | `UdpLayout.Binary` | `Binary` (smallest) or `Text` (readable) |
| `BaseUrl` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `UdpHost`, `UdpPort` | from the key | UDP address |
| `Timeout` | 10 seconds | How long to wait for an HTTPS answer |
| `UdpReplyTimeout` | 1.5 seconds | How long to wait for the UDP replies |
| `MaxRetries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `MinInterval` | 1 second | Time between two positions of the same aircraft |
| `Log` | none | An `Action<string>` that receives debug messages |
| `LinkSupervision` | `new LinkSupervisionOptions()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

The client is `IDisposable` and `IAsyncDisposable`: dispose of it to close its UDP socket and its HTTPS connections. One client can be shared by several tasks; its UDP sends go one at a time. Every call takes an optional `CancellationToken`.

### Calls

* `SendPositionAsync(position, transport, radius, altitudeDelta)` returns a `SendResult`: `Accepted` (`true`, or `null` when no UDP answer came back), `Traffic` (aircraft only), `Advisories` (the activities announced in an area around the position, most often drone operations, empty when there is none), `Transport`, `Skipped` when the library did not send because the same aircraft was sent less than `MinInterval` ago or a newer position replaced this one (`Traffic` and `Advisories` then repeat the last ones received), and `Link`, the `LinkStatus` after a UDP send (`null` over HTTPS).
* `LinkStatus` is the current `LinkStatus`; `SetLinkObserver(observer)` registers a `LinkObserver` (state changes and offline warnings); `NotifyNetworkChanged()` tells the client the network changed, so the next send rebinds first; `NotifyNetworkChanged(network)` does the same with the identity of the network your platform reported, and ignores the same network reported again.
* `SendPositionsAsync(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `BatchResult`: `AcceptedCount` and `Refused`, each refused position with its `Index`, `Id`, `Reason`, `Field` and `Message`. One refused position never fails the others.
* `GetTrafficAsync(latitude, longitude, radius, altitudeMin, altitudeMax, ids)` and `GetTrafficInBoxAsync(minLatitude, minLongitude, maxLatitude, maxLongitude, ...)` return a `TrafficResult`: `Traffic` (aircraft only), `Advisories` and the `Limits` the API applied. `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `HealthAsync()` returns the public health answer of the API, as a `JsonElement`.

### `Position`

| Property | Required | Unit |
| --- | --- | --- |
| `Id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `Latitude`, `Longitude` | Yes | Decimal degrees |
| `Altitude` | Yes | Metres above mean sea level (AMSL) |
| `GroundSpeed` | Yes | Metres per second |
| `Course` | Yes | Degrees, true |
| `AircraftType` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` (constants in `AircraftTypes`) |
| `Status` | No, `AIRBORNE` | `AircraftStatus.Airborne` or `AircraftStatus.Grounded` |
| `LastUpdate` | No, now | Time of the fix, seconds since the epoch, UTC |
| `VerticalRate` | No | Metres per second |
| `CallSign` | No | Text shown to others |
| `RfIds` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `Accuracy`, `AltitudeAccuracy` | No | Metres |

`Position` is a record: `position with { Latitude = 50.70 }` gives the next position of the same aircraft. The library checks it before sending and throws `ArgumentException` when it cannot be sent (an id with a space, a latitude out of range, a type that only the Network itself uses).

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### `TrafficItem`

`Id` is the identifier the SafeSky Network shows, never the sender's own identifier. `Altitude`, `GroundSpeed`, `Course` and `VerticalRate` are `null` when not known, `Distance` (metres) is `null` for a box query, `CallSign` and `TransponderType` are `null` when not known.

An advisory is a `TrafficItem` too, returned in the `Advisories` list of a result and never in `Traffic`, whichever way the answer came (the API returns it apart over HTTPS; a UDP reply or an older server puts it among the aircraft with `TransponderType` `ADVISORY`, and the library moves it). Its position is the centre of the announced area, its `Altitude` the maximum altitude of the activity, its `CallSign` the name the operator gave it, and `IsAdvisory` is true. Over HTTPS it also carries `Advisory`: `Radius` in metres (a circle of this radius always holds the whole area), `Remarks` from the operator when given, and `Area`, the outline as a GeoJSON geometry (a `JsonElement?`, `null` for an area around a point). Over UDP, `Advisory` carries the `Radius` only, when the reply carries it (`Remarks` and `Area` are then `null`); a reply without it gives the item without `Advisory`.

### Errors

* `RefusedException`: the API refused the message. `Reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `Field` names the field, `Refusal.Message` explains it.
* `RateLimitedException`: still limited after waiting as asked. `RetryAfter` is what the API last asked for.
* `TransportException`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air".

All three derive from `SafeSkyNetworkException`. A `key_revoked` refusal over UDP also sets the link state to `KeyRevoked`, so an app can tell a revoked key from a lost link.

If the certificate of the API cannot be verified, your system has no usable certificate store. This happens most often in slim Linux container images: install the `ca-certificates` package, and check that the clock of the system is right.

## Tests

```
dotnet run --project tests
```

The tests need no package and no network: they run the client against local stand ins that verify signatures as the API does. They include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. The link scenarios of the README at the root of the repository run in `tests/LinkTests.cs` against a fake transport and a fake clock (`link_s1_quiet_link` to `link_s15_repeated_platform_signal`): no sleep for the backoff, no network. S10 does not apply: a datagram send in .NET never blocks.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
