# Changelog

## 0.3.0, 17 December 2026

First public version.

* `SendPositionAsync` publishes a position and receives the traffic around it, over UDP (the binary layout by default, the text layout on request) or HTTPS. `SendPositionsAsync` publishes batches over HTTPS, gzipped and split at 500. `GetTrafficAsync` and `GetTrafficInBoxAsync` read the traffic around a point or in an area over HTTPS; `ids`, the ids you publish your own aircraft under, keeps your aircraft out of the answer.
* Every message is signed (SS-HMAC, on both transports). The client waits after `429` as asked, retries after `502`, `503`, `504` and network errors, keeps one position a second per aircraft, and gathers the parts of a UDP reply.
* The UDP link stays alive in flight, as in the SafeSky app: a reply is the only proof the link works, five seconds of silence rebind the socket, rebinds are spaced 5, 10, 20 and 30 seconds. `LinkStatus`, `SetLinkObserver` and `NotifyNetworkChanged(network)` tell your app what happens; offline errors are quiet and counted; there is never a fallback to HTTPS in the air. Shared scenarios S1 to S15 (S10 does not apply: a datagram send never blocks).
* Advisories are listed apart from the aircraft, in `Advisories` beside `Traffic`, over both transports: over HTTPS with their radius, remarks and outline, over UDP with their radius when the reply carries it.
* Every aircraft type of the SafeSky Network may be sent, `UAV` included; `MILITARY`, `STATIC_OBJECT` and `SLACKLINE` are refused before sending.
* `Units` converts between the units of the API and the units pilots read: feet and metres, knots and metres per second, feet per minute and metres per second, nautical miles and kilometres.
* The demo circuit flies a complete flight from a real airfield as an app on board does: nothing before take off, every position over UDP, a landing notice at the end. `--fault` reproduces a classic mistake, so you can watch the technical check name it.
* Passes the shared test vectors of the SafeSky Network API. .NET 10 and later (tested on .NET 10 and 11, on Linux and Windows), with a symbols package and Source Link, no dependency.
