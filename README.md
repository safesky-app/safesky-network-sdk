# SafeSky Network API libraries

Client libraries of the SafeSky Network API, one folder per language, and the test vectors they share with the API. Every library is a full client: it signs every message, sends binary UDP by default, keeps the link alive in flight, and passes the shared vectors. The documentation of each one, from the install line to the full reference, is on the SafeSky Network Developer Portal: https://developers.safesky-network.com/docs/libraries

| Folder | Language | Package | Tests | Live check |
| --- | --- | --- | --- | --- |
| `node/` | Node.js 18+, ES modules with TypeScript declarations | npm `@safesky/network` | `node --test` | `node examples/live-check.mjs <key>` |
| `python/` | Python 3.9+ | PyPI `safesky-network` | `PYTHONPATH=src python3 -m unittest discover -s tests` | `PYTHONPATH=src python3 examples/live_check.py <key>` |
| `kotlin/` | Kotlin/JVM, Android compatible (Java 8 bytecode) | Maven Central `app.safesky:safesky-network-kotlin` | `gradle test` | `gradle liveCheck --args="<key>"` |
| `kotlin/android/` | Kotlin, Android 7 (API 24) and later: the platform layer on the Kotlin core | Maven Central `app.safesky:safesky-network-android` | `ANDROID_HOME=<sdk> gradle :android:test` | the Kotlin one |
| `java/` | Java 11+ | Maven Central `app.safesky:safesky-network-java` | `mvn test` | `mvn -q package -DskipTests && java -cp target/classes examples/LiveCheck.java <key>` |
| `swift/` | Swift, iOS 15, macOS 12, watchOS 8, tvOS 15 | Swift package `SafeSkyNetwork`, published from its own repository, https://github.com/safesky-app/safesky-network-swift | `swift test` | `swift run LiveCheck <key>` |
| `dart/` | Dart 3, Flutter | pub.dev `safesky_network` | `dart pub get && dart test` | `dart run example/live_check.dart <key>` |
| `csharp/` | .NET 10 | NuGet `SafeSky.Network` | `dotnet run --project tests` | `dotnet run --project examples/LiveCheck -- <key>` |
| `go/` | Go 1.24+ | module `safesky-network.com/sdk/go` | `go test ./...` | `go run ./examples/live_check <key>` |
| `c/` | C99, `libssnet` (portable core without heap or OS, POSIX client, HTTPS through libcurl) | source release | `make test SSN_WITH_CURL=1` | `make examples SSN_WITH_CURL=1 && ./build/curl/live_check <key>` |
| `test-vectors/` | All | | `network-api-vectors.json`: keys, signatures, datagrams and replies | |

Every library has only its language's standard library as runtime dependency (Kotlin: the Kotlin standard library; C: libcurl for HTTPS only). A platform layer (`kotlin/android/`) depends on its core and on the platform's own framework, nothing else. A live check needs a sandbox key (`ssn_test_`), created with an app on the Developer Portal.

## Releases

Each library has its own version and its own tags, `<folder>/v<version>` (for example `node/v0.2.0`), and its own `CHANGELOG.md`. A library's folder in this repository is always the state of its last release, and appears with its first release. Every release passes the tests, the shared vectors and a live check against the sandbox before it is published, then is published from this repository by its workflow in `.github/workflows/`, with the GitHub release that carries its notes.

The npm package is published with provenance: `npm audit signatures` in your project checks that the package you installed was built by this repository's workflow from the tagged source.

`tools/release.mjs` checks that every version string of a library agrees with its manifest and its CHANGELOG (`node tools/release.mjs check node`).

## Contributing

Issues and pull requests are welcome here. The libraries are maintained in SafeSky's source repository and this one follows it at every release: an accepted pull request is applied there and arrives here with the next release of the library.

## Licence

The code of the libraries is under the Apache License 2.0 (`LICENSE` and `NOTICE`), copyright SafeSky SRL. Connecting to the SafeSky Network with them is governed by the SafeSky Network Terms, which every developer accepts on the SafeSky Network Developer Portal.

## Test vectors

`test-vectors/network-api-vectors.json` is the reference every library and the API must pass, so none of them can disagree on a signature or a datagram.

* The signing part comes from the API's own first vectors.
* The datagram and reply part is produced by `test-vectors/generate.py` with the Python library, and checked by the tests of the API.
* When the file changes, the API runs its tests on it first, then every library.

## Link supervision

Every library keeps the UDP link alive in flight the way the SafeSky app does. This section is the contract every library proves with its tests: the state machine lives in `src/link.js` (Node.js), `link.py` (Python), `LinkSupervisor.java` (Java), `Link.kt` (Kotlin), `LinkSupervisor.swift` (Swift), `lib/src/link.dart` (Dart), `Link.cs` (C#), `link.go` (Go) and the link section of `src/ssn_client.c` (C), each with its scenario tests.

**The model in one paragraph.** A reply from the server (traffic, an empty sky or a refusal) is the only proof the link works. Five seconds without a reply (since the last reply or, before any reply, since the first send), noticed at an unanswered send, make the link lost and rebind the socket inside that send: close, resolve the host again, bind on a new local port. Rebinds are spaced 5, 10, 20, 30 s (cap) plus 0 to 1 s of jitter, reset by a reply or by `notifyNetworkChanged()`. A dead socket (EBADF, closed) rebinds at once. Offline errors are quiet and counted, one warning per 30 s. No HTTPS fallback. The app reads `linkState` (connecting, connected, degraded, lost, keyRevoked) and the counters.

**Parameters** (all configurable, these defaults in every language): reply wait 1.5 s; 5 s of silence before a rebind (the SafeSky app's own watchdog value); backoff 5, 10, 20, 30 s cap plus 0 to 1 s jitter; rebind limit 10 s; send limit 1 s where the OS can hold a send; startup grace 3 s; one offline warning per 30 s.

**How a library is built for it.** The supervisor is a pure state machine over an injectable transport (open, send, receive with timeout, close) and an injectable monotonic clock. The tests inject a fake transport and a fake clock; no test sleeps and no test needs the network. Every library maps its platform's errors to the three classes of the specification (offline, dead socket, other) and lists the codes it maps in its README.

### Shared scenarios

Every library implements each scenario as a test whose name carries the scenario id (for example `link_s1_quiet_link`). A scenario that cannot apply to a language (S10 where a send never blocks) is listed in the README as not applicable, with the reason.

| Id | Scenario | Expected |
| --- | --- | --- |
| S1 | Quiet link: replies stop | Unanswered sends while the silence since the last reply is under 5 s set `degraded` and do not rebind. The first unanswered send at 5 s of silence or more sets `lost` and rebinds: the transport is opened again, the host is resolved again, the local port is new. The tests advance the clock 2 s between sends, so the 1st and 2nd unanswered sends are `degraded` and the 3rd is `lost`. Before any reply the silence counts from the first send, and the state stays `connecting` until it is `lost`. |
| S2 | Backoff while replies stay absent | The following rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, each at most 1 s later than that. Sends between rebinds go on through the current socket and are counted. |
| S3 | A reply resets everything | One reply with zero aircraft after S2 sets `connected`, `unanswered` 0, `rebinds` 0; the next outage starts again at 5 s. |
| S4 | A refusal is life | A refusal reply resets the counters like a traffic reply, and is still raised to the caller as a refusal. |
| S5 | Platform signal | `notifyNetworkChanged()` within 3 s of the first send changes nothing. After the grace, during a backoff, it brings the rebind forward: the next send (or the signal itself, where the library has a loop) rebinds first, and the backoff restarts at 5 s. |
| S6 | Rebind fails | The transport refuses to open, or exceeds the rebind limit (10 s): the send returns unanswered, the client stays usable, the next rebind follows the backoff, nothing is left half open (the old socket is closed exactly once). |
| S7 | Dead socket | The send raises the language's EBADF or closed socket error: the client rebinds at once, the send counts as unanswered and returns without an exception; a second such error inside the same send does not loop. |
| S8 | Offline errors are quiet | ENETUNREACH (or another offline class error) on send: no exception to the caller, counted as unanswered, one warning in 30 s whatever the number of sends. |
| S9 | Other errors surface | An error outside the two classes is raised to the caller as a transport error, as in 0.1.0. |
| S10 | A send never blocks | A transport that holds the send: the call returns after the send limit, counted as unanswered. Not applicable where the OS send is non blocking (say so in the README). |
| S11 | Replace, never queue | A second position of the same aircraft arrives while the first is being sent: the older waiting one is skipped, the newest goes, the cadence rule still holds. |
| S12 | State is exposed | The state change callback sees `connecting`, `connected`, `degraded`, `lost`, `connected`, in that order, each once, through S1 to S3. The result of each send carries the state. |
| S13 | Clock jumps are ignored | The supervisor measures silence on the monotonic clock, so a wall clock change is never seen. In the tests: an hour of monotonic time followed by an answered send is `connected` with no rebind (time alone never rebinds, only an unanswered send does); an unanswered send after an hour of monotonic silence is `lost`. |
| S14 | Key revoked | A `403 key_revoked` refusal reply: raised to the caller as a refusal, the state becomes `keyRevoked`, no rebind follows (the link works), and the next ordinary reply sets `connected` again. |
| S15 | Repeated platform signal | `notifyNetworkChanged` with the identity of a network: the first report of a network is recorded, even during the grace; the same identity reported again, after the grace and during a backoff, changes nothing; another identity brings the rebind forward as in S5; a call without identity counts every time, as before. Every library but Swift, which ignores identical path reports inside its path monitor instead (code, not a unit test: the monitor is the system's). |

When a scenario is added or changed here, every library's tests follow in the same change.

### Traffic engine scenarios

The traffic engine is the optional store above the client for the apps that fly, in Kotlin today; Swift runs the same list when it has one. Each scenario is a test against a fake client and an injected clock, its name carrying the id (in Kotlin, `TrafficEngineTest`). No network, no sleep.

| Id | Scenario | Expected |
| --- | --- | --- |
| E1 | Newer replaces, older is dropped | An item replaces the stored one only when its `last_update` is newer. An older one (a late part of a previous reply) and one with the same `last_update` change nothing. |
| E2 | Missing, removed, back | An aircraft missing from an answer ages; past 45 s a tick removes it and returns its id; the next answer that holds it stores it again, current. |
| E3 | States and uncertainty | At 29 s `CURRENT` with an uncertainty radius of 0; at 31 s `STALE` with ground speed times age; a `GROUNDED` aircraft 0; at 46 s absent from the picture even before a tick. |
| E4 | Advisory kept, then removed | An advisory stays while answers hold it (its `advisory` object kept when a datagram returns it without one), is never in the picture of the aircraft, and is removed 60 s after the last answer that held it. An advisory found among the aircraft goes to the advisories. |
| E5 | Own ids | An item carrying one of `ownIds` is never stored; every query passes `ownIds` as `ids`; with none, no `ids` are passed. |
| E6 | One callback per merge, outside the lock | A merge that stores two aircraft and an advisory calls `onTrafficUpdated` once with both ids and `onAdvisoriesUpdated` once; a merge that changes nothing calls nothing; another thread can read the engine from inside a callback; a tick reports the ids it removed. |
| E7 | No torn snapshot | One thread merges fifty aircraft at a time while another reads the picture: every picture holds all fifty, of one merge. |
| E8 | No reply, and the transport stays the app's | An unanswered UDP send (`accepted` null) calls `onNoReply` with the position; a send skipped for the cadence does not; each send passes the transport the app gave; the result is returned unchanged and its traffic and advisories are merged. |
| E9 | Link state forwarded | A state change seen by the client's link observer reaches `onLinkStateChanged` with the client's `LinkStatus`; `close` removes the engine's observer from the client. |
| E10 | Order of the picture | Sorted by distance when the items carry one, the others after them by `id`; `clear` empties it. |

### Platform layers

A core stays a plain library of its language, with its standard library as its only dependency, so it runs on servers as well as on phones and its scenarios run on any machine. What needs the operating system (a `Context` on Android) lives in a **platform layer**: a separate artefact on top of the core, in the core's folder and release, named after the platform, with the platform's framework as its only other dependency. The layers follow what the SafeSky app does on each platform.

| Platform | Layer | What it adds | Status |
| --- | --- | --- | --- |
| iOS and Apple platforms | none needed: `Network.framework` needs no app context, so the Swift core already watches the path, the flow's viability and better paths, and detects a socket iOS closed | | built |
| Android | `kotlin/android/`, `app.safesky:safesky-network-android` | the default network callback as the platform signal, with the identity of the network (S15); a UDP socket on the default route while it reaches the internet, bound to the cellular network when it does not (the Wi-Fi of a traffic receiver), the host resolved through it; a cellular network that went away is a dead socket (A1 to A4) | built |
| Flutter | a package on `dart/`, the connectivity stream and the app lifecycle as the signal, the Android side through `safesky-network-android` | | planned |

**Android scenarios**, in `kotlin/android/src/test` on the JVM, against a fake of the system's routes (`NetworkRoutes`): no Android class runs in a test.

| Id | Scenario | Expected |
| --- | --- | --- |
| A1 | Default route with internet | The socket is a plain one on the default route; the cellular network is not even asked for. |
| A2 | Default route without internet | The socket is bound to the cellular network, the host is resolved through it, the datagram leaves; closing the transport closes that socket. |
| A3 | No route with internet | The open fails with an offline failure (quiet, counted by the core), never an exception to the app. |
| A4 | The cellular network went away | A send on a socket bound to a network the system replaced or dropped throws a dead socket failure, so the core replaces the socket at once. |

**What stays with the app**, whatever the layer, and every mobile README says so in a section of its own: keeping the process alive in flight (a foreground service of type `location` on Android, the location background mode on iOS), keeping the sends going (recovery is paced by sends), showing the link state to the pilot, and the platform's own rules (threads, the key, the altitude).

## Rules for a new library

* A full client, not a signing helper: the two calls (send a position and receive the traffic around it, get traffic in an area), both transports, binary UDP by default, signing, backoff on 429, retries on 502, 503 and 504, the one second cadence per aircraft, reassembly of UDP replies, and every field of a UDP reply item, the radius of an advisory included (flag `0x10` in the binary layout, a fourteenth element in the text layout), so the item after an advisory is read whole.
* Link supervision as above, proven by the shared scenarios S1 to S15. What needs the operating system goes in a platform layer, never in the core.
* The address follows the key prefix: `ssn_test_` the sandbox, `ssn_live_` the live SafeSky Network.
* Passes the shared test vectors.
* Ships the demo circuit example, which flies one complete flight that passes every criterion of the technical check of the SafeSky Network Developer Portal. It sends the call sign `DEMO`, so the check scores its flights as demo flights, never used for a submission. The reference is `node/examples/demo-circuit.mjs`, identical instant by instant to the synthetic flight of the Developer Portal; the nine circuits fly the same profile:
  * Starts and ends at the default airfield, the same in every library: Baisy-Thy Ultralight Airfield (OurAirports `EBBY`), 50.56814, 4.435219, 160 m. Options take another airfield (`--lat`, `--lng`, `--elevation`), the take off and landing heading (`--heading`, 250 degrees true), the height above the airfield (400 m), the speed (30 m/s), the minutes in the air (16, the route scaled to it), the interval (1 s, the interval to keep in the air), the aircraft `--id` and type, the transport (`udp`, the default, or `https` for a desk test) and the layout.
  * **The route.** In metres in the frame of the take off (f ahead along the heading, l to the left): `[0,0] [2000,0] [5500,-2500] [8000,2500] [4500,6000] [1500,1500] [-1500,1500] [-1500,0] [0,0]`: the climb out, a local tour of four legs, a 45 degree join of a left hand circuit, downwind, base and final, the landing where it took off. Between two legs the aircraft turns on an arc tangent to both, of radius R.
  * **Scale and turns.** With P the length of the polyline, Δ the signed turn at each inner point (left positive) and G = Σ (2 tan(|Δ|/2) − |Δ|), the flown length at scale k is k P − R G. R is a rate one turn, speed divided by 3 degrees a second in radians; k = (speed × minutes × 60 + R G) / P. When a leg cannot hold its two turns (F = the smallest of leg length / (tan(|Δa|/2) + tan(|Δb|/2)) at scale 1, and R > k F), then k = speed × minutes × 60 / (P − F G) and R = k F. The time in the air is the flown length divided by the speed.
  * **To latitude and longitude.** The point (f, l) is the destination from the airfield at the bearing heading − atan2(l, f) in degrees and the distance hypot(f, l).
  * **The profile of an app on board:** nothing before take off, the first position is the first airborne one, at the airfield elevation, climbing at 3 m/s with `vertical_rate` 3 to the height; the route; a descent at 3 m/s with `vertical_rate` −3 timed to end at the landing; then the landing notice, 10 seconds of `GROUNDED` positions at the airfield at speed 0, course 0, vertical rate 0 and the airfield elevation; then stop. Identical in the nine circuits and in the synthetic flight of the Developer Portal (the check scores a flight that ends with a landing notice; the note *Airborne before moving* must not fire on the circuit, which moves from its first position). The course is the bearing to the point one second ahead (one second back to the point itself in the last second of the route), so speed, course and vertical rate always agree with the movement; no jump in position or altitude.
  * **The transport.** `--transport udp`, the default, carries the whole flight, landing notice included, as an app on board does; `https` sends every position over HTTPS, for a desk test; any other value is refused with a message.
  * Positions are sent on the planned clock (the step times the interval since the start), whatever a request took; `last_update` is the wall clock in whole seconds; altitude is sent in whole metres.
  * `--fault` reproduces one classic mistake, so the check can be exercised from any language: `knots` (ground speed times 1.944), `feet` (altitude times 3.281), `fpm` (vertical rate times 196.85), `ellipsoid` (altitude plus 45 m), `jump` (the position 2 km east once every 120 s in the air), `new-id` (the id gets a `-2` suffix after half the airborne time, kept until the end). Each fault fails the criterion it targets; feet also break the vertical rate, which the report says.
  * The header comment of each example says so: the route; the transport (publish only while you fly, over UDP); the call sign `DEMO`, scored by the check as a demo flight and never used for a submission, which needs flights of your own integration; a run takes real time (old timestamps and more than one position a second per aircraft are refused).
* Its documentation page follows the layout of the Python one (install, first position, demo circuit, transports, reference, errors, safety), in visitor copy rules: no hyphens or dashes in prose.
