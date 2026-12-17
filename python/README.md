# SafeSky Network API for Python

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It needs Python 3.9 or later and nothing else.

## Install

```
pip install safesky-network
```

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```python
from safesky_network import Client, Position

with Client("ssn_test_...") as client:
    result = client.send_position(Position(
        id="my-aircraft-1",        # your own identifier for this aircraft, never a name or an email
        latitude=50.6943,
        longitude=4.3907,
        altitude=450,              # metres AMSL (above mean sea level)
        ground_speed=42,           # metres per second
        course=270,                # degrees, true
        aircraft_type="MOTORPLANE",
    ))
    for aircraft in result.traffic:
        print(aircraft.id, aircraft.aircraft_type, aircraft.distance, "m")
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

## Fly a demo circuit

```
export SAFESKY_NETWORK_KEY=ssn_test_...
python examples/demo_circuit.py
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `send_position` | `send_position`, `send_positions`, `get_traffic`, `get_traffic_in_box` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `accepted` is `None` and the next position follows | Retried, then `TransportError` |

```python
client = Client(key)                        # UDP, binary layout
client = Client(key, udp_layout="text")     # UDP, readable layout, for debugging
client = Client(key, transport="https")     # HTTPS for every send_position
client.send_position(position, transport="https", radius=10000)   # one call over HTTPS
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new local port is bound. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `send_position` returns within the reply wait with `accepted` set to `None`, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not raised. Only a refusal by the API, or an error that is not a network condition, raises.
* **Tell the client when the network changes.** Call `notify_network_changed()` when your platform reports a new network: the next send rebinds first, whatever the backoff. Pass the identity of the network your platform reported, `notify_network_changed("wifi:ClubHouse")`, and the same network reported again is ignored, so a platform that repeats its signal never rebinds a working socket. Without it the client still recovers, five seconds of silence later.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older returns `skipped`).
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```python
result = client.send_position(position)
if result.link is not None:                       # None over HTTPS
    if result.link.state is LinkState.CONNECTED:
        show_safesky(online=True)
    elif result.link.state is LinkState.KEY_REVOKED:
        ask_to_replace_the_key()                  # the link works, the key does not
    else:
        show_safesky(online=False)                # connecting, degraded or lost: the client is recovering

client.set_link_observer(LinkObserver(
    state_changed=lambda state: badge.update(state),
    warning=lambda message: log.warning(message),  # at most one per 30 s
))
```

`LinkState` is `CONNECTING` (no reply yet), `CONNECTED`, `DEGRADED` (unanswered sends, under five seconds of silence), `LOST` (five seconds without a reply, recovering) or `KEY_REVOKED`. `LinkStatus` adds `unanswered_sends`, `rebinds` since the last reply and `seconds_since_last_reply`. The parameters are those of the API specification (section 4.8) and can be changed with `link_supervision=LinkSupervisionOptions(...)` at creation; keep the defaults unless you have a reason.

Socket errors are classified by their errno as the specification asks: offline (`ENETUNREACH`, `ENETDOWN`, `EHOSTUNREACH`, `EHOSTDOWN`, `EADDRNOTAVAIL`, `ECONNREFUSED`, `ECONNRESET`, `EPERM`, `ETIMEDOUT`, `EAGAIN`, a failed host lookup, a timeout) is quiet and counted; dead socket (`EBADF`, `ENOTCONN`, `EPIPE`, `ECANCELED`, `ENOTSOCK`) is replaced at once; anything else raises `TransportError`. The offline warnings also go to the `safesky_network` logger.

## Reference

### `Client(api_key, **options)`

| Option | Default | Meaning |
| --- | --- | --- |
| `transport` | `"udp"` | `"udp"` or `"https"`, used by `send_position` |
| `udp_layout` | `"binary"` | `"binary"` (smallest) or `"text"` (readable) |
| `base_url` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udp_address` | from the key | UDP address as a `(host, port)` tuple |
| `timeout` | `10.0` | Seconds to wait for an HTTPS answer |
| `udp_reply_timeout` | `1.5` | Seconds to wait for the UDP replies |
| `max_retries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `min_interval` | `1.0` | Seconds between two positions of the same aircraft |
| `link_supervision` | `LinkSupervisionOptions()` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

### Calls

* `send_position(position, transport=None, radius=None, altitude_delta=None)` returns a `SendResult`: `accepted` (`True`, or `None` when no UDP answer came back), `traffic`, `transport`, `skipped` when the library did not send because the same aircraft was sent less than `min_interval` ago or a newer position replaced this one (`traffic` and `advisories` then repeat the last ones received), and `link`, the `LinkStatus` after a UDP send (`None` over HTTPS). `traffic` holds the aircraft around the position and `advisories` the advisories, over both transports (see below).
* `link_status` is the current `LinkStatus`; `set_link_observer(observer)` registers a `LinkObserver` (state changes and offline warnings); `notify_network_changed(network=None)` tells the client the network changed, so the next send rebinds first (the same `network` reported again is ignored).
* `send_positions(positions)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, and returns a `BatchResult`: `accepted_count` and `refused`, each refused position with its `index`, `id`, `reason`, `field` and `message`. One refused position never fails the others.
* `get_traffic(latitude, longitude, radius=None, altitude_min=None, altitude_max=None, ids=None)` and `get_traffic_in_box(min_latitude, min_longitude, max_latitude, max_longitude, ...)` return a `TrafficResult`: `traffic`, `advisories` and the `limits` the API applied. `ids` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
* `health()` returns the public health answer of the API.

Each `TrafficItem` of `traffic` has `id`, `latitude`, `longitude`, `altitude`, `last_update`, `ground_speed`, `course`, `aircraft_type`, `status`, `vertical_rate`, `call_sign`, `transponder_type` and `distance` (metres from the point you asked about, `None` for a box). `id` is the identifier the SafeSky Network shows, never the sender's own `id`.

`advisories` holds the advisories around you, apart from the aircraft: an advisory announces an activity in an area, most often a drone operation, rather than an aircraft in flight. It is a `TrafficItem` too, with `transponder_type` `ADVISORY`, its position at the centre of the area and `altitude` the maximum altitude of the activity. Over HTTPS it also carries `advisory`, an `Advisory` with `radius` (metres from the centre, a circle that always holds the whole area), `remarks` (free text from the operator, when given) and `area` (the outline as a GeoJSON geometry object, a plain dict, when the operator declared one). Over UDP the datagram never carries the outline or the remarks; when it carries the radius, `advisory` holds the radius only. Keep the outline your map received over HTTPS on the ground, and in the air never call `get_traffic` for it, since an airborne app sends nothing over HTTPS. Whatever the transport and the age of the server, `traffic` never contains an advisory and `advisories` never contains an aircraft.

### `Position`

| Field | Required | Unit |
| --- | --- | --- |
| `id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `latitude`, `longitude` | Yes | Decimal degrees |
| `altitude` | Yes | Metres above mean sea level (AMSL) |
| `ground_speed` | Yes | Metres per second |
| `course` | Yes | Degrees, true |
| `aircraft_type` | Yes | `UNKNOWN`, `GLIDER`, `PARA_GLIDER`, `HAND_GLIDER`, `HELICOPTER`, `PARACHUTE`, `MOTORPLANE`, `JET`, `AIRSHIP`, `BALLOON`, `GYROCOPTER`, `FLEX_WING_TRIKES`, `PARA_MOTOR`, `THREE_AXES_LIGHT_PLANE`, `PAV` |
| `status` | No, `AIRBORNE` | `AIRBORNE` or `GROUNDED` |
| `last_update` | No, now | Time of the fix, seconds since the epoch, UTC |
| `vertical_rate` | No | Metres per second |
| `call_sign` | No | Text shown to others |
| `rf_ids` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `accuracy`, `altitude_accuracy` | No | Metres |

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

### Errors

* `RefusedError`: the API refused the message. `reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `refusal.field` names the field, `refusal.message` explains it.
* `RateLimitedError`: still limited after waiting as asked. `retry_after` is in seconds.
* `TransportError`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air".

A `key_revoked` refusal over UDP also sets the link state to `KEY_REVOKED`, so an app can tell a revoked key from a lost link.

If the certificate of the API cannot be verified, your Python has no certificate store: install `certifi` (`pip install certifi`), which the library then uses, or with Python from python.org on macOS run "Install Certificates.command".

## Tests

```
PYTHONPATH=src python -m unittest discover -s tests
```

The tests include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. The link scenarios of the README at the root of the repository run in `tests/test_link.py` against a fake transport and a fake clock (`test_link_s1_quiet_link` and so on): no sleep for the backoff, no network. S10 does not apply: a datagram send on a Python socket never blocks.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
