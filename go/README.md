# SafeSky Network API for Go

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It needs Go 1.24 or later and nothing else: only the standard library. A `Client` is safe for concurrent use by several goroutines.

## Install

```
go get safesky-network.com/sdk/go
```

The package is named `safeskynetwork`.

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```go
package main

import (
	"context"
	"fmt"
	"log"

	safeskynetwork "safesky-network.com/sdk/go"
)

func main() {
	client, err := safeskynetwork.NewClient("ssn_test_...")
	if err != nil {
		log.Fatal(err)
	}
	defer client.Close()

	result, err := client.SendPosition(context.Background(), safeskynetwork.Position{
		ID:           "my-aircraft-1", // your own identifier for this aircraft, never a name or an email
		Latitude:     50.6943,
		Longitude:    4.3907,
		Altitude:     450, // metres AMSL (above mean sea level)
		GroundSpeed:  42,  // metres per second
		Course:       270, // degrees, true
		AircraftType: "MOTORPLANE",
	})
	if err != nil {
		log.Fatal(err)
	}
	for _, aircraft := range result.Traffic {
		if aircraft.Distance != nil {
			fmt.Println(aircraft.ID, aircraft.AircraftType, *aircraft.Distance, "m")
		}
	}
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

## Fly a demo circuit

```
export SAFESKY_NETWORK_KEY=ssn_test_...
go run ./examples/demo_circuit
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `SendPosition` | `SendPosition`, `SendPositions`, `Traffic`, `TrafficInBox` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `Accepted` is `nil` and the next position follows | Retried, then `*TransportError` |

```go
client, err = safeskynetwork.NewClient(key)                                                  // UDP, binary layout
client, err = safeskynetwork.NewClient(key, safeskynetwork.WithUDPLayout(safeskynetwork.Text))  // UDP, readable layout, for debugging
client, err = safeskynetwork.NewClient(key, safeskynetwork.WithTransport(safeskynetwork.HTTPS)) // HTTPS for every SendPosition

// One call over HTTPS:
result, err = client.SendPosition(ctx, position, safeskynetwork.Via(safeskynetwork.HTTPS), safeskynetwork.WithRadius(10000))
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `SendPosition` returns within the reply wait with `Accepted` set to `nil`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not returned. Only a refusal by the API, or an error that is not a network condition, is returned.
* **Tell the client when the network changes.** Call `NotifyNetworkChanged()` when your platform reports a new network: the next send rebinds first, whatever the backoff. Without it the client still recovers, five seconds of silence later. Pass the identity of the network your platform reported, `NotifyNetworkChanged("100:cellular")`, and the same network reported again is ignored, so a platform that repeats its signal never rebinds a working socket. Without an identity every call counts.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older returns `Skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```go
result, err := client.SendPosition(ctx, position)
if err == nil && result.Link != nil {              // Link is nil over HTTPS
	switch result.Link.State {
	case safeskynetwork.Connected:
		showSafeSky(true)
	case safeskynetwork.KeyRevoked:
		askToReplaceTheKey()                       // the link works, the key does not
	default:
		showSafeSky(false)                         // connecting, degraded or lost: the client is recovering
	}
}

client.SetLinkObserver(safeskynetwork.LinkObserver{
	StateChanged: func(state safeskynetwork.LinkState) { badge.Update(state) },
	Warning:      func(message string) { log.Println(message) },   // at most one per 30 s
})
```

`LinkState` is `Connecting` (no reply yet), `Connected`, `Degraded` (unanswered sends, under five seconds of silence), `Lost` (five seconds without a reply, recovering) or `KeyRevoked`. `LinkStatus` adds `UnansweredSends`, `Rebinds` since the last reply and `SinceLastReply`. The parameters are those of the API specification (section 4.8) and can be changed with `WithLinkSupervision`; keep the defaults of `DefaultLinkSupervision()` unless you have a reason.

Socket errors are classified by their errno as the specification asks: offline (`ENETUNREACH`, `ENETDOWN`, `EHOSTUNREACH`, `EHOSTDOWN`, `EADDRNOTAVAIL`, `ECONNREFUSED`, `ECONNRESET`, `EPERM`, `ETIMEDOUT`, `EAGAIN`, a resolver failure, a timeout) is quiet and counted; dead socket (`EBADF`, `ENOTCONN`, `EPIPE`, `ECANCELED`, `ENOTSOCK`, a closed connection) is replaced at once; anything else is a `*TransportError`.

## Reference

### `NewClient(key string, opts ...Option) (*Client, error)`

| Option | Default | Meaning |
| --- | --- | --- |
| `WithTransport(t)` | `UDP` | `UDP` or `HTTPS`, used by `SendPosition` |
| `WithUDPLayout(l)` | `Binary` | `Binary` (smallest) or `Text` (readable) |
| `WithBaseURL(url)` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `WithUDPAddress(host, port)` | from the key | UDP address |
| `WithTimeout(d)` | `10 * time.Second` | Time to wait for an HTTPS answer |
| `WithUDPReplyTimeout(d)` | `1500 * time.Millisecond` | Time to wait for the UDP replies |
| `WithMaxRetries(n)` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `WithMinInterval(d)` | `time.Second` | Time between two positions of the same aircraft |
| `WithHTTPClient(h)` | its own | The `*http.Client` used for HTTPS, for a proxy or your own certificate store |
| `WithLinkSupervision(l)` | `DefaultLinkSupervision()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

A key that does not start with `ssn_test_` or `ssn_live_` returns a `*ValidationError`. Call `Close` when you are done: it releases the UDP socket.

### Calls

Every call takes a `context.Context` first. Cancelling it stops the call, including the wait for UDP replies and the wait before a retry.

* `SendPosition(ctx, position, opts...)` returns a `*SendResult`: `Accepted` (a pointer to `true`, or `nil` when no UDP answer came back), `Traffic` (aircraft only), `Advisories` (the activities announced in an area around the position, most often drone operations, empty when there is none), `Transport`, `Skipped` when the library did not send because the same aircraft was sent less than the minimum interval ago or a newer position replaced this one (`Traffic` and `Advisories` then repeat the last ones received), and `Link`, the `*LinkStatus` after a UDP send (`nil` over HTTPS). Options: `Via(UDP)` or `Via(HTTPS)` for this call, and over HTTPS `WithRadius(metres)` and `WithAltitudeDelta(metres)`.
* `LinkStatus()` is the current `LinkStatus`; `SetLinkObserver(observer)` registers a `LinkObserver` (state changes and offline warnings); `NotifyNetworkChanged(network...)` tells the client the network changed, so the next send rebinds first (`network` is optional; the same `network` reported again is ignored).
* `SendPositions(ctx, positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `*BatchResult`: `AcceptedCount` and `Refused`, each refused position with its `Index`, `ID`, `Reason`, `Field` and `Message`. One refused position never fails the others.
* `Traffic(ctx, latitude, longitude, radius, opts...)` (radius in metres, `0` for the API's default) and `TrafficInBox(ctx, minLatitude, minLongitude, maxLatitude, maxLongitude, opts...)` return a `*TrafficResult`: `Traffic` (aircraft only), `Advisories` and the `Limits` the API applied. Options: `AltitudeMin(metres)`, `AltitudeMax(metres)` and `OwnIds(ids...)`. `OwnIds` lists the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `Health(ctx)` returns the public health answer of the API.

### `Position`

| Field | Required | Unit |
| --- | --- | --- |
| `ID` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `Latitude`, `Longitude` | Yes | Decimal degrees |
| `Altitude` | Yes | Metres above mean sea level (AMSL) |
| `GroundSpeed` | Yes | Metres per second |
| `Course` | Yes | Degrees, true |
| `AircraftType` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` |
| `Status` | No, `Airborne` | `Airborne` or `Grounded` |
| `LastUpdate` | No, now | Time of the fix, seconds since the epoch, UTC |
| `VerticalRate` | No | Metres per second, set with `safeskynetwork.Float(-1.5)` |
| `CallSign` | No | Text shown to others |
| `RfIDs` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `Accuracy`, `AltitudeAccuracy` | No | Metres, set with `safeskynetwork.Float` |

Optional fields left empty (`nil`, `""`, `0` for `LastUpdate`) are not sent. `Validate()` checks a position the way the library does before sending; the API checks everything again.

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### `TrafficItem`

`ID` is the identifier the SafeSky Network shows, never the sender's own identifier. `Altitude` is `nil` when it is not known, `Distance` (metres) is `nil` for a box query, `CallSign` and `TransponderType` are empty when not known.

An advisory is a `TrafficItem` too, returned in the `Advisories` list of a result and never in `Traffic`, whichever way the answer came (the API returns it apart over HTTPS; a UDP reply or an older server puts it among the aircraft with `TransponderType` `ADVISORY`, and the library moves it). Its position is the centre of the announced area, its `Altitude` the maximum altitude of the activity, its `CallSign` the name the operator gave it, and `IsAdvisory()` is true. Over HTTPS it also carries `Advisory`: `Radius` in metres (a circle of this radius always holds the whole area), `Remarks` from the operator when given, and `Area`, the outline as a GeoJSON geometry (`map[string]any`, `nil` for an area around a point). A UDP reply never carries the outline or the remarks; when it carries the radius, `Advisory` holds the radius only (`Remarks` empty, `Area` `nil`), and otherwise `Advisory` is `nil`. Keep the outline your map received over HTTPS on the ground.

### Errors

Test errors with `errors.As`:

* `*RefusedError`: the API refused the message. `Reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `Field` names the field, `Message` explains it, `Status` is the status code.
* `*RateLimitedError`: still limited after waiting as asked. `RetryAfter` is the time the API asked for. It is a kind of refusal: `errors.As(err, &refused)` with a `*RefusedError` finds it too.
* `*TransportError`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. It wraps the underlying error, so `errors.Is(err, context.DeadlineExceeded)` works. Being offline over UDP is not an error: see "In the air". A `key_revoked` refusal over UDP also sets the link state to `KeyRevoked`, so an app can tell a revoked key from a lost link.
* `*ValidationError`: the library refused a position or an option before sending anything.

Every error of the first three kinds implements `safeskynetwork.Error`.

```go
var refused *safeskynetwork.RefusedError
if errors.As(err, &refused) && refused.Reason == "units" {
	log.Printf("check the altitude: %s", refused.Message)
}
```

If the certificate of the API cannot be verified, the system has no certificate store, which is common in minimal container images (scratch or distroless): install the `ca-certificates` package, point `SSL_CERT_FILE` at a certificate bundle, or give the client your own with `WithHTTPClient`. The library does not retry that error.

## Tests

```
go test ./...
```

The tests include the shared test vectors of the SafeSky Network API (`sdk/test-vectors`), which the API and every library pass, so they never disagree on a signature or a datagram. They run the client against local stand ins of the HTTPS and UDP API that verify signatures as the API does. The link scenarios of `sdk/README.md` run in `link_test.go` against a fake transport and a fake clock (`TestLink_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send in Go never blocks.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal: https://developers.safesky-network.com/docs

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
