# Changelog

## 0.3.0, 17 December 2026

First public version.

* `sendPosition` publishes a position and receives the traffic around it, over UDP (the binary layout by default, the text layout on request) or HTTPS. `sendPositions` publishes batches over HTTPS, gzipped and split at 500. `getTraffic` and `getTrafficInBox` read the traffic around a point or in an area over HTTPS; `ids`, the ids you publish your own aircraft under, keeps your aircraft out of the answer.
* Every message is signed (SS-HMAC, on both transports). The client waits after `429` as asked, retries after `502`, `503`, `504` and network errors, keeps one position a second per aircraft, and gathers the parts of a UDP reply.
* The UDP link stays alive in flight, as in the SafeSky app: a reply is the only proof the link works, five seconds of silence rebind the socket, rebinds are spaced 5, 10, 20 and 30 seconds. `linkStatus`, `setLinkObserver` and `notifyNetworkChanged(networkId)` tell your app what happens; offline errors are quiet and counted; there is never a fallback to HTTPS in the air. Shared scenarios S1 to S15 (S10 does not apply: a datagram send on the JVM never blocks).
* Advisories are listed apart from the aircraft, in `advisories` beside `traffic`, over both transports: over HTTPS with their radius, remarks and outline, over UDP with their radius when the reply carries it.
* Every aircraft type of the SafeSky Network may be sent, `UAV` included; `MILITARY`, `STATIC_OBJECT` and `SLACKLINE` are refused before sending.
* `Units` converts between the units of the API and the units pilots read: feet and metres, knots and metres per second, feet per minute and metres per second, nautical miles and kilometres.
* The demo circuit flies a complete flight from a real airfield as an app on board does: nothing before take off, every position over UDP, a landing notice at the end. `--fault` reproduces a classic mistake, so you can watch the technical check name it.
* `Datagrams` gives the signed datagram of a position and reads one reply datagram, for an app that keeps its own UDP socket.
* `safesky-network-android`, the Android library on top of the core (Android 7, API 24, and later): `AndroidNetwork.attach` follows the system's default network, binds the UDP socket to the cellular network when the Wi-Fi of a traffic receiver has no internet, and warns once per stay in the background without a foreground service.
* `TrafficEngine` (`app.safesky.network.engine`) is included as a preview: an optional store above the client for the apps that fly, merging every answer by `id`, ageing the aircraft and keeping advisories apart. Its interface may still change before the version that announces it.
* Previews 0.3.0-beta.1 to 0.3.0-beta.6 were sent to partners before this version; everything they held is in it.
* Passes the shared test vectors of the SafeSky Network API. Kotlin/JVM, Java 8 bytecode, the Kotlin standard library as its only dependency.
