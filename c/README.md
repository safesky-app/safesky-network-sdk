# SafeSky Network API for C

Connect what you build to the SafeSky Network: send the position of an aircraft and receive the traffic around it.

The library is a full client. It signs every message, waits when the API asks it to, retries what is worth retrying, sends at most one position per second per aircraft and puts together replies cut into several datagrams. An integration built on it behaves the way the technical check of the SafeSky Network Developer Portal expects.

It is written in C99 and comes in two layers, both in `libssnet` with one header, `safesky_network.h`:

* **The portable core** needs no heap and no operating system, for tracker firmware on a microcontroller: signing, the datagrams of both layouts, the decoding of replies and answers, and the signed headers for a device that has its own HTTP stack.
* **The POSIX client**, for Linux and macOS, sends over UDP with sockets and over HTTPS with libcurl. Without libcurl it offers UDP only, and its HTTPS calls say so.

It needs a C99 compiler and nothing else, plus libcurl for HTTPS. Every public name starts with `ssn_`.

## Install

Download `safesky-network-c-<version>.tar.gz` from the releases of the library on GitHub (https://github.com/safesky-app/safesky-network-sdk/releases, the tags `c/v<version>`), unpack it, and in its folder:

```
make install SSN_WITH_CURL=1
```

Each tarball comes with its SHA-256 and a build provenance attestation, which you can check with the GitHub CLI:

```
gh attestation verify safesky-network-c-<version>.tar.gz --repo safesky-app/safesky-network-sdk
```

`make install` builds the library with HTTPS and installs `safesky_network.h`, `libssnet.a` and `libssnet.pc` under `/usr/local` (choose another place with `PREFIX=`). Leave out `SSN_WITH_CURL=1` for a UDP only library that does not need libcurl. Then build your program with:

```
cc app.c $(pkg-config --cflags --libs libssnet) -o app
```

or, without `pkg-config`, `cc app.c -lssnet -lcurl -lpthread -o app`.

## Your first position

Create an app and a sandbox key in the SafeSky Network Developer Portal, then:

```c
#include <stdio.h>
#include <safesky_network.h>

int main(void) {
    ssn_client *client;
    ssn_error err;
    ssn_position p;
    ssn_send_result result;
    size_t i;

    if (ssn_client_new("ssn_test_...", NULL, &client, &err) != SSN_OK) {
        fprintf(stderr, "%s\n", err.message);
        return 1;
    }
    ssn_position_init(&p);
    p.id = "my-aircraft-1";              /* your own identifier for this aircraft, never a name or an email */
    p.latitude = 50.6943;
    p.longitude = 4.3907;
    p.altitude = 450;                    /* metres AMSL (above mean sea level) */
    p.ground_speed = 42;                 /* metres per second */
    p.course = 270;                      /* degrees, true */
    p.aircraft_type = SSN_TYPE_MOTORPLANE;
    if (ssn_send_position(client, &p, NULL, &result, &err) == SSN_OK) {
        for (i = 0; i < result.traffic_count; i++)
            printf("%s %s %u m\n", result.traffic[i].id, ssn_type_name(result.traffic[i].aircraft_type),
                   result.traffic[i].distance);
        ssn_send_result_free(&result);
    } else {
        fprintf(stderr, "%s\n", err.message);
    }
    ssn_client_free(client);
    return 0;
}
```

A key that starts with `ssn_test_` reaches the sandbox, which shows a copy of the live traffic over Europe. A key that starts with `ssn_live_` reaches the live SafeSky Network. The library picks the address from the key.

## Fly a demo circuit

```
make examples
export SAFESKY_NETWORK_KEY=ssn_test_...
./build/udp/demo_circuit
```

A simulated aircraft takes off from a real airfield (Baisy-Thy, Belgium), climbs at 3 m/s to 400 m, flies a local tour, joins the circuit, lands where it took off and sends its landing notice: 16 minutes in the air, and you see its track build up in the sandbox. It publishes as an app on board does, only while it flies: nothing before take off, `AIRBORNE` positions over UDP every second, then 10 seconds of `GROUNDED` positions after the landing, then nothing. A run takes real time: the API refuses old timestamps and more than one position a second per aircraft.

The demo sends the call sign `DEMO`. The technical check scores its flight so you can read the check, and lists it as a demo flight: a submission needs flights of your own integration.

Add `--fault knots` (or `feet`, `fpm`, `ellipsoid`, `jump`, `new-id`) to reproduce one classic mistake and watch the check name it. Other options: `--lat`, `--lng`, `--elevation` (another airfield), `--heading` (take off and landing), `--height`, `--speed`, `--minutes`, `--interval`, `--id`, `--type`, `--transport udp|https` (`https` for a desk test), `--layout binary|text`. `--transport https` needs `make examples SSN_WITH_CURL=1`: run `./build/curl/demo_circuit`. The default, `udp`, needs no libcurl.

## Two transports

| | UDP (default) | HTTPS |
| --- | --- | --- |
| For | An app or a device on board, from take off to its landing notice, on mobile networks | Servers that track aircraft, and reading traffic: a map, a display, an app on the ground |
| Calls | `ssn_send_position` | `ssn_send_position`, `ssn_send_positions`, `ssn_get_traffic`, `ssn_get_traffic_in_box` |
| Message size | About 80 bytes (binary layout) | A few hundred bytes plus headers |
| No answer | Not an error: `answered` is false and the next position follows | Retried, then `SSN_ERR_TRANSPORT` |
| Needs | Nothing more | libcurl, built with `SSN_WITH_CURL=1` |

```c
ssn_options o;
ssn_options_init(&o);                         /* UDP, binary layout */
o.udp_layout = SSN_LAYOUT_TEXT;               /* UDP, readable layout, for debugging */
o.transport = SSN_TRANSPORT_HTTPS;            /* HTTPS for every ssn_send_position */
ssn_client_new(key, &o, &client, &err);

ssn_send_options s = {SSN_TRANSPORT_HTTPS, 10000, 0};    /* one call over HTTPS, radius 10000 m */
ssn_send_position(client, &p, &s, &result, &err);
```

## In the air

In flight the link is cellular and unstable, and it rarely fails cleanly: the device stays "connected" while datagrams are lost, the operator drops the port mapping, the system closes a socket. The client keeps the UDP link alive on its own, the way the SafeSky app does, so your code only sends positions and reads a state.

* **A reply is the only proof the link works.** Five seconds without a reply rebind the socket: it is closed, the host is resolved again, a new socket is bound on a new local port. The next rebinds are spaced 5, 10, 20, then 30 seconds apart (plus up to one second of jitter), until a reply comes back. A socket the system closed is replaced at once.
* **No answer is never an error.** `ssn_send_position` returns `SSN_OK` within the reply wait with `answered` false, and the next position follows. Offline errors (no route, no network, no resolver) are counted, not returned. Only a refusal by the API, or an error that is not a network condition, is returned.
* **Tell the client when the network changes.** Call `ssn_client_notify_network_changed` when your platform reports a new network (a new interface, a new address): the next send rebinds first, whatever the backoff. Without it the client still recovers, five seconds of silence later. When your platform tells which network it reports (its handle, its name or its transport), call `ssn_client_notify_network_changed_to(client, "100:cellular")` instead: the same network reported again is then ignored, so a platform that repeats its signal never rebinds a working socket. The identity is copied into the client, truncated beyond 63 bytes (`SSN_NETWORK_ID_SIZE`); `NULL` counts every call, as `ssn_client_notify_network_changed` does.
* **Positions never pile up.** One send at a time; a newer position of the same aircraft replaces one still waiting (the older returns `skipped`).
* **A rebind never holds a send.** The host is resolved on a helper thread within the rebind limit (10 seconds), and the socket is non blocking.
* **No fallback to HTTPS.** In the air HTTPS carries too much overhead and times out most of the time. HTTPS stays for the ground, servers, batches and area queries.

Read the state from the result of each send, or from the client, and show it to the pilot:

```c
ssn_send_position(client, &p, NULL, &result, &err);
if (result.has_link) {                              /* false over HTTPS */
    switch (result.link.state) {
    case SSN_LINK_CONNECTED: show_safesky(true); break;
    case SSN_LINK_KEY_REVOKED: ask_to_replace_the_key(); break; /* the link works, the key does not */
    default: show_safesky(false); break;            /* connecting, degraded or lost: the client is recovering */
    }
}

static void on_link(ssn_link_state state, void *user) { update_badge(ssn_link_state_name(state)); }
static void on_warning(const char *message, void *user) { log_line(message); } /* at most one per 30 s */
ssn_link_observer observer = {on_link, on_warning, NULL};
ssn_client_set_link_observer(client, &observer);
```

`ssn_link_state` is `SSN_LINK_CONNECTING` (no reply yet), `SSN_LINK_CONNECTED`, `SSN_LINK_DEGRADED` (unanswered sends, under five seconds of silence), `SSN_LINK_LOST` (five seconds without a reply, recovering) or `SSN_LINK_KEY_REVOKED`. `ssn_link_status` (from `ssn_client_link_status`) adds `unanswered_sends`, `rebinds` since the last reply and `since_last_reply` (with `has_last_reply`). The parameters are those of the API specification (section 4.8) and live in `options.link`; keep the defaults of `ssn_link_supervision_init` unless you have a reason.

Socket errors are classified by their errno as the specification asks: offline (`ENETUNREACH`, `ENETDOWN`, `EHOSTUNREACH`, `EHOSTDOWN`, `EADDRNOTAVAIL`, `ECONNREFUSED`, `ECONNRESET`, `EPERM`, `ETIMEDOUT`, `EAGAIN`, `ENOBUFS`, a resolver failure, a resolver that overruns the limit) is quiet and counted; dead socket (`EBADF`, `ENOTCONN`, `EPIPE`, `ECANCELED`, `ENOTSOCK`) is replaced at once; anything else is `SSN_ERR_TRANSPORT`.

## Reference

### `ssn_client_new(api_key, options, &client, &err)`

Start the options from `ssn_options_init`, which sets the defaults below. `options` may be `NULL` for the defaults. Free the client with `ssn_client_free`.

| Option | Default | Meaning |
| --- | --- | --- |
| `transport` | `SSN_TRANSPORT_UDP` | `SSN_TRANSPORT_UDP` or `SSN_TRANSPORT_HTTPS`, used by `ssn_send_position` |
| `udp_layout` | `SSN_LAYOUT_BINARY` | `SSN_LAYOUT_BINARY` (smallest) or `SSN_LAYOUT_TEXT` (readable) |
| `base_url` | from the key | HTTPS address, for example `http://localhost:8090` for a local API |
| `udp_host`, `udp_port` | from the key | UDP address |
| `timeout` | `10.0` | Seconds to wait for an HTTPS answer |
| `udp_reply_timeout` | `1.5` | Seconds to wait for the UDP replies |
| `max_retries` | `3` | Retries after a 429, a 502, 503 or 504, or a network error |
| `min_interval` | `1.0` | Seconds between two positions of the same aircraft |
| `ca_file` | `NULL` | A CA bundle for HTTPS, when the system has none |
| `link` | `ssn_link_supervision_init` | Silence before a rebind (5 s), rebind intervals (5 to 30 s plus 1 s of jitter), rebind limit (10 s), startup grace (3 s), offline warning interval (30 s) |

### Calls

Every call returns `SSN_OK` or an error code, and fills the `ssn_error` you pass (or `NULL`). Results own their arrays: free each one with its `_free` function.

* `ssn_send_position(client, &position, &send_options, &result, &err)` fills an `ssn_send_result`: `answered` (false when no UDP answer came back), `accepted`, `traffic` and `traffic_count` (aircraft only), `advisories` and `advisories_count` (the activities announced in an area around the position, most often drone operations, `NULL` and 0 when there is none), `transport`, `skipped` when the library did not send because the same aircraft was sent less than `min_interval` ago or a newer position replaced this one while it waited (`traffic` and `advisories` then repeat the last ones received), and after a UDP send `has_link` with `link`, the state of the UDP link. `send_options` may be `NULL`; it sets `transport`, and `radius` and `altitude_delta` in metres over HTTPS (0 leaves the API's default). Free with `ssn_send_result_free`.
* `ssn_client_link_status(client, &status)` fills the current `ssn_link_status`; `ssn_client_set_link_observer(client, &observer)` registers an `ssn_link_observer` (state changes and offline warnings, `NULL` clears it); `ssn_client_notify_network_changed(client)` tells the client the network changed, so the next send rebinds first; `ssn_client_notify_network_changed_to(client, network)` does the same with the identity of the network your platform reported, and ignores the same network reported again.
* `ssn_send_positions(client, positions, count, &result, &err)` sends the aircraft your app tracks over HTTPS, in batches of at most 500, gzipped when large, and fills an `ssn_batch_result`: `accepted_count` and `refused`, each refused position with its `index` in your array, `id` and `refusal` (`reason`, `field`, `message`). One refused position never fails the others. Free with `ssn_batch_result_free`.
* `ssn_get_traffic(client, latitude, longitude, &traffic_options, &result, &err)` and `ssn_get_traffic_in_box(client, min_latitude, min_longitude, max_latitude, max_longitude, &traffic_options, &result, &err)` fill an `ssn_traffic_result`: `traffic` and `traffic_count` (aircraft only), `advisories` and `advisories_count`, and the `limits` the API applied. `traffic_options` may be `NULL`; it sets `radius`, the optional `altitude_min` and `altitude_max`, and `ids`. `ids` are the ids you publish your own aircraft under, separated by commas (one for an app, several for a batch, 50 at most): they stay out of the answer, as in the reply to a position, even while you are not publishing. Free with `ssn_traffic_result_free`.
* `ssn_health(client, &result, &err)` fills the public health answer of the API: `ok`, `api`, `backend`, `udp_port` and the `raw` JSON.

A client can be shared between threads: UDP sends go out one at a time, and HTTPS calls of one client one at a time.

### `ssn_position`

Start from `ssn_position_init`. The strings are borrowed for the duration of the call, never copied.

| Field | Required | Unit |
| --- | --- | --- |
| `id` | Yes | Your own stable identifier, at most 20 characters, never personal data |
| `latitude`, `longitude` | Yes | Decimal degrees |
| `altitude` | Yes | Metres above mean sea level (AMSL) |
| `ground_speed` | Yes | Metres per second |
| `course` | Yes | Degrees, true |
| `aircraft_type` | Yes | `SSN_TYPE_UNKNOWN`, `SSN_TYPE_GLIDER`, `SSN_TYPE_PARA_GLIDER`, `SSN_TYPE_HAND_GLIDER`, `SSN_TYPE_HELICOPTER`, `SSN_TYPE_PARACHUTE`, `SSN_TYPE_MOTORPLANE`, `SSN_TYPE_JET`, `SSN_TYPE_AIRSHIP`, `SSN_TYPE_BALLOON`, `SSN_TYPE_GYROCOPTER`, `SSN_TYPE_FLEX_WING_TRIKES`, `SSN_TYPE_PARA_MOTOR`, `SSN_TYPE_THREE_AXES_LIGHT_PLANE`, `SSN_TYPE_PAV` |
| `status` | No, `SSN_AIRBORNE` | `SSN_AIRBORNE` or `SSN_GROUNDED` |
| `last_update` | No, now | Time of the fix, seconds since the epoch, UTC. 0 means now |
| `vertical_rate` | No | Metres per second, with `has_vertical_rate` |
| `call_sign` | No | Text shown to others, `NULL` for none |
| `rf_ids`, `rf_id_count` | No | At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID) |
| `accuracy`, `altitude_accuracy` | No | Metres, with `has_accuracy` and `has_altitude_accuracy` |

Altitude is the trap: the API wants metres AMSL (above mean sea level), corrected as close to it as you can. Most phones and GNSS chips give a height above the WGS 84 ellipsoid, tens of metres away from it in Europe. The SafeSky Network API expects the altitude corrected to come as close as possible to AMSL. On iOS, `CLLocation.altitude` is already above mean sea level: send it as it is. On Android, the height above the WGS 84 ellipsoid has always been available (`Location.getAltitude()`), while the altitude above mean sea level only came natively with Android 14 (API level 34, 2023): on Android 14 and later, send `Location.getMslAltitudeMeters()` when `hasMslAltitude()` is true; before, compute it yourself from the ellipsoid height and a geoid model.

In a traffic item, the optional values have a `has_` flag (`has_altitude`, `has_distance`, `has_call_sign` and so on). `distance` is in metres from the point you asked about, absent for an area query.

An advisory is an `ssn_traffic_item` too, returned in the `advisories` array of a result and never in `traffic`, whichever way the answer came (the API returns it apart over HTTPS; a UDP reply or an older server puts it among the aircraft with `transponder_type` `ADVISORY`, and the library moves it). Its position is the centre of the announced area, its `altitude` the maximum altitude of the activity, its `call_sign` the name the operator gave it, and `is_advisory` is true. Over HTTPS it also carries its area: `has_advisory_radius` with `advisory_radius` in metres (a circle of this radius always holds the whole area) and `advisory_remarks`, the operator's free text (empty when none, truncated beyond `SSN_TEXT_REMARKS_SIZE`, 64 bytes, like a call sign). The GeoJSON outline (`area`) is not decoded by this library: draw the circle. Over UDP it carries the radius only, when the reply carries it (`has_advisory_radius` and `advisory_radius`, with `advisory_remarks` empty); a reply without it gives the item without its area.

### Errors

* `SSN_ERR_REFUSED`: the API refused the message. `err.refusal.reason` is a stable key you can test in code (`units`, `missing_field`, `aircraft_type`, `cadence`, `signature`, `key_revoked` and others), `err.refusal.field` names the field, `err.refusal.message` explains it.
* `SSN_ERR_RATE_LIMITED`: still limited after waiting as asked. It is a kind of refusal (`ssn_is_refused` is true for both), and `err.retry_after` is in seconds when `err.has_retry_after` is true.
* `SSN_ERR_TRANSPORT`: the API could not be reached after the retries (HTTPS), or the UDP socket failed for a reason that is not a network condition. Being offline over UDP is not an error: see "In the air". A `key_revoked` refusal over UDP also sets the link state to `SSN_LINK_KEY_REVOKED`, so an app can tell a revoked key from a lost link.
* `SSN_ERR_INVALID`: the library refused the position before sending, and `err.message` says why (an aircraft type a client may not send, an `id` that is too long, and so on).
* `SSN_ERR_UNSUPPORTED`: an HTTPS call in a library built without libcurl.

If the certificate of the API cannot be verified, the system has no certificate store that libcurl can use: install the CA certificates of the system (the `ca-certificates` package on most Linux distributions) or give a bundle with the `ca_file` option.

## Firmware

The core is four files, `src/ssn_sha256.c`, `src/ssn_core.c`, `src/ssn_codec.c` and `src/ssn_json.c`, with `include/safesky_network.h` and `src/ssn_internal.h`. Copy them into your firmware project, or link `libssnet_core.a`. The core:

* never allocates and makes no operating system call: everything goes into buffers and structures you supply;
* needs from the C library only `memcpy`, `memset`, `memcmp`, `memchr`, `strlen`, `strcmp`, `strncmp` and `strcpy`. It formats and reads numbers itself, so no `printf` with floating point support is needed;
* compiles for 32 bit Arm microcontrollers (`armv7m`) with `-ffreestanding`, and uses less than 2 KB of stack.

### Buffers to reserve

| What | Size |
| --- | --- |
| One position datagram, either layout | `SSN_DATAGRAM_SIZE`, 512 bytes. A position with a call sign and one `rf_id` takes 84 bytes in the binary layout, about 130 in the text layout |
| One reply datagram | `SSN_REPLY_SIZE`, 4096 bytes, the largest datagram the API sends |
| The aircraft of one reply datagram | `SSN_REPLY_ITEMS_MAX` (20) items of `ssn_traffic_item` (272 bytes each on a 64 bit system) |
| The aircraft of a whole reply | `SSN_UDP_TRAFFIC_MAX` (50) items, or fewer: an array that is too small keeps the nearest aircraft |
| The derived keys | One `ssn_keys`, 104 bytes. Keep it instead of the API key |

### Sending over UDP

```c
static ssn_keys keys;                 /* once, at start: ssn_keys_derive(api_key, &keys) */
static ssn_cadence_slot cadence[1];   /* one slot per aircraft the device sends */

void on_fix(const ssn_position *p, double uptime_seconds) {
    uint8_t datagram[SSN_DATAGRAM_SIZE];
    size_t len;
    if (!ssn_cadence_check(cadence, 1, p->id, uptime_seconds, p->last_update, 1.0)) return;
    if (ssn_encode_datagram(&keys, p, SSN_LAYOUT_BINARY, datagram, sizeof datagram, &len) != SSN_OK) return;
    /* drop any datagram still waiting on the socket, then send datagram, len bytes */
    ssn_cadence_record(cadence, 1, p->id, uptime_seconds, p->last_update);
}

void on_datagram(const uint8_t *data, size_t len) {
    static ssn_traffic_item items[SSN_REPLY_ITEMS_MAX];
    ssn_reply reply;
    if (ssn_decode_reply(data, len, &reply, items, SSN_REPLY_ITEMS_MAX) != SSN_OK) return;
    if (reply.kind == SSN_REPLY_REFUSAL) { /* reply.refusal.reason says what to fix */ return; }
    /* part reply.index of reply.total: reply.count items in items, nearest first; an item with is_advisory true
       is an activity announced in an area (most often drones), not an aircraft, with its radius in metres when
       has_advisory_radius is true */
}
```

Wait about one and a half seconds for every part from 1 to `total`, keep what arrived, and drop late parts before you send the next position. No reply is normal now and then: send the next position at the usual interval and never resend the same one.

The core has no socket, so the link supervision of the client (see "In the air") is yours to write, and it is short: note the time of the last reply (or of the first position, before any reply); when a position goes unanswered five seconds or more after it, close the socket, resolve the host again and open a new one; space the following reopenings 5, 10, 20, then 30 seconds apart until a reply comes back; a reply of any kind, a refusal included, starts the silence again. Never switch to HTTPS in the air.

### Using your own HTTP stack

The core prepares everything an HTTPS request needs; your stack only sends it.

1. Write the body with `ssn_position_json` (one position) or `ssn_positions_json` (a batch of at most 500).
2. Make the date with `ssn_format_date` from the UTC clock, and a nonce with `ssn_format_uuid4` from 16 random bytes of your device.
3. Call `ssn_sign_http(&keys, "POST", "/v1/positions", query, host, date, nonce, body, body_len, &headers)`. The query is the text after `?` exactly as you send it, and `host` is the `Host` header you send (with the port when it is not the default one).
4. Send the headers `Authorization: <headers.authorization>`, `X-SS-Date: <headers.date>`, `X-SS-Nonce: <headers.nonce>`, `X-SS-Alg: SS-HMAC-SHA256-V1`, `Content-Type: application/json` and the body.
5. Read a 2xx answer with `ssn_decode_answer` (or `ssn_decode_batch_answer`), and a refusal with `ssn_decode_refusal`. Call a decoder once with a capacity of 0 to learn how many items the answer carries: `traffic_total` aircraft and `advisory_total` advisories. `ssn_decode_answer` writes the aircraft first (`count` of them), then the advisories (`advisory_count`, from `items[count]`), whether the API returned the advisories in their own array or an older server left them among the aircraft.

On a 429, wait the seconds of `Retry-After`; on a 502, 503, 504 or no answer, wait 1, 2, then 4 seconds with some randomness. Make a new date and nonce for every attempt, because a nonce is accepted once. Never retry another 4xx: the refusal says what to fix. The core does not gzip; one position is far below the size where it would help.

### The clock

The core has no clock: you give it the time.

* `last_update` is the UTC time of the fix, in whole seconds since the epoch, never 0 in the core. Take it from the GNSS receiver, which gives UTC in its NMEA sentences; GPS time itself runs 18 seconds ahead of UTC. The API refuses a position older than 45 seconds or more than 10 seconds ahead.
* The date of an HTTPS request (`ssn_format_date`) must be within 5 minutes of the server's clock.
* The cadence helpers take any clock that only moves forward, in seconds, such as the uptime of the device.

## Tests

```
make test SSN_WITH_CURL=1
```

The tests include the shared test vectors of the SafeSky Network API (`test-vectors/`, at the root of the repository), which the API and every library pass, so they never disagree on a signature or a datagram. The client tests run against a local HTTP server and a local UDP server that check every signature as the API does. Built without `SSN_WITH_CURL=1`, `make test` runs the vectors and the UDP tests and skips the HTTPS ones. The gzip tests read the batches back with zlib; leave it out with `SSN_TEST_ZLIB=0`. The link scenarios of the README at the root of the repository run in `tests/test_link.c` against a fake transport and a fake clock (`link: S1 quiet link` to `link: S15 repeated platform signal`): no sleep for the backoff, no network. S10 does not apply: the socket is non blocking, so a send the system cannot take returns `EAGAIN` at once and is counted as unanswered.

## Safety

The traffic you receive is the part of the picture the SafeSky Network knows about. It never replaces visual lookout, radio, procedures and good airmanship.

## Documentation

The full documentation, including the raw protocol for developers who write their own client, is on the SafeSky Network Developer Portal.

## Licence

The code of the library is under the Apache License 2.0 (`LICENSE` and `NOTICE` in this folder), copyright SafeSky SRL. Connecting to the SafeSky Network with it is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.
