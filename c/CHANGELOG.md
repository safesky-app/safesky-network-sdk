# Changelog

## 0.3.1, 17 December 2026

* The description of `libssnet.pc` says what your app or device does with it: it publishes its position to the SafeSky Network and shows the traffic around it.

## 0.3.0, 17 December 2026

First public version.

* `ssn_send_position` publishes a position and receives the traffic around it, over UDP (the binary layout by default, the text layout on request) or HTTPS. `ssn_send_positions` publishes batches over HTTPS, gzipped and split at 500. `ssn_get_traffic` and `ssn_get_traffic_in_box` read the traffic around a point or in an area over HTTPS; `ssn_traffic_options.ids`, the ids you publish your own aircraft under, keeps your aircraft out of the answer.
* Every message is signed (SS-HMAC, on both transports). The client waits after `429` as asked, retries after `502`, `503`, `504` and network errors, keeps one position a second per aircraft, and gathers the parts of a UDP reply.
* The UDP link stays alive in flight, as in the SafeSky app: a reply is the only proof the link works, five seconds of silence rebind the socket, rebinds are spaced 5, 10, 20 and 30 seconds. `ssn_client_link_status`, `ssn_client_set_link_observer` and `ssn_client_notify_network_changed_to` tell your app what happens; offline errors are quiet and counted; there is never a fallback to HTTPS in the air. Shared scenarios S1 to S15 (S10 does not apply: the socket is non blocking).
* Advisories are listed apart from the aircraft, in `advisories` beside `traffic`, over both transports: over HTTPS with their radius, remarks and outline, over UDP with their radius when the reply carries it.
* Every aircraft type of the SafeSky Network may be sent, `UAV` included; `MILITARY`, `STATIC_OBJECT` and `SLACKLINE` are refused before sending.
* `ssn_feet_to_metres` and its seven companions, in the portable core, convert between the units of the API and the units pilots read: feet and metres, knots and metres per second, feet per minute and metres per second, nautical miles and kilometres.
* The demo circuit flies a complete flight from a real airfield as an app on board does: nothing before take off, every position over UDP, a landing notice at the end. `--fault` reproduces a classic mistake, so you can watch the technical check name it.
* `libssnet` in two parts: a portable core without heap and without OS calls, for firmware (signing, both UDP layouts, the replies), and a POSIX client on top of it, with HTTPS through libcurl. The `User-Agent` header carries the version of the library.
* Passes the shared test vectors of the SafeSky Network API. C99; libcurl for HTTPS only.
