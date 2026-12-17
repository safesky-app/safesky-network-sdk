# Changelog

## 0.3.2, 17 December 2026

* The package description on PyPI says what your app does with it: it publishes its position to the SafeSky Network and shows the traffic around it.

## 0.3.1, 17 December 2026

The first version on PyPI, the same library as 0.3.0: 0.3.0 was tagged but never reached PyPI, its publication stopped before the upload.

## 0.3.0, 17 December 2026

First public version.

* `send_position` publishes a position and receives the traffic around it, over UDP (the binary layout by default, the text layout on request) or HTTPS. `send_positions` publishes batches over HTTPS, gzipped and split at 500. `get_traffic` and `get_traffic_in_box` read the traffic around a point or in an area over HTTPS; `ids`, the ids you publish your own aircraft under, keeps your aircraft out of the answer.
* Every message is signed (SS-HMAC, on both transports). The client waits after `429` as asked, retries after `502`, `503`, `504` and network errors, keeps one position a second per aircraft, and gathers the parts of a UDP reply.
* The UDP link stays alive in flight, as in the SafeSky app: a reply is the only proof the link works, five seconds of silence rebind the socket, rebinds are spaced 5, 10, 20 and 30 seconds. `link_status`, `set_link_observer` and `notify_network_changed(network)` tell your app what happens; offline errors are quiet and counted; there is never a fallback to HTTPS in the air. Shared scenarios S1 to S15 (S10 does not apply).
* Advisories are listed apart from the aircraft, in `advisories` beside `traffic`, over both transports: over HTTPS with their radius, remarks and outline, over UDP with their radius when the reply carries it.
* Every aircraft type of the SafeSky Network may be sent, `UAV` included; `MILITARY`, `STATIC_OBJECT` and `SLACKLINE` are refused before sending.
* `safesky_network.units` converts between the units of the API and the units pilots read: feet and metres, knots and metres per second, feet per minute and metres per second, nautical miles and kilometres.
* The demo circuit flies a complete flight from a real airfield as an app on board does: nothing before take off, every position over UDP, a landing notice at the end. `--fault` reproduces a classic mistake, so you can watch the technical check name it.
* Passes the shared test vectors of the SafeSky Network API. Python 3.9 and later, standard library only.
