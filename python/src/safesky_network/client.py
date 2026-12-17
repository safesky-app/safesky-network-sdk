"""The SafeSky Network API client (API specification 4.7 and 4.8).

Two calls cover most integrations:

* :meth:`Client.send_position` sends the position of one aircraft and returns the traffic around it, over UDP
  (binary by default) or HTTPS;
* :meth:`Client.get_traffic` returns the traffic around a point, over HTTPS.

Signing, retries, waiting when the API asks for it, splitting of UDP replies, the one second cadence per
aircraft and the supervision of the UDP link in flight are handled here, so an integration built on this client
behaves as the technical check expects and keeps working on an unstable cellular link.
"""

from __future__ import annotations

import gzip
import json
import logging
import random
import socket
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from typing import Any, Callable, Dict, Iterable, List, Optional, Tuple

from . import _codec, _signing
from .errors import RateLimitedError, RefusedError, TransportError
from .link import (DatagramTransport, LinkObserver, LinkState, LinkStatus, LinkSupervisionOptions, LinkSupervisor,
                   UdpTransport, UdpTransportFailure, open_within)
from .models import BatchResult, Position, Refusal, SendResult, TrafficItem, TrafficResult, split_advisories

__all__ = ["Client", "SANDBOX", "PRODUCTION"]

logger = logging.getLogger("safesky_network")

#: Addresses per kind of key (specification 8.2 and 8.3). The prefix of the key picks one.
SANDBOX = {"base_url": "https://sandbox-api.safesky-network.com", "udp": ("sandbox-udp.safesky-network.com", 52100)}
PRODUCTION = {"base_url": "https://api.safesky-network.com", "udp": ("udp.safesky-network.com", 52100)}

MAX_BATCH = 500
MAX_TRAFFIC_IDS = 50  # ids one traffic query may leave out (API: GET /v1/traffic, id)
GZIP_ABOVE_BYTES = 1024
USER_AGENT = "safesky-network-python/0.3.1"


def _ssl_context() -> ssl.SSLContext:
    """The system's certificates, or certifi's when it is installed (Python from python.org on macOS ships
    without a certificate store until "Install Certificates.command" is run)."""
    try:
        import certifi  # type: ignore

        return ssl.create_default_context(cafile=certifi.where())
    except ImportError:
        return ssl.create_default_context()


def _transport_error(what: str, error: Exception) -> TransportError:
    reason = getattr(error, "reason", error)
    if isinstance(reason, ssl.SSLCertVerificationError):
        return TransportError(f"{what}: the certificate of the API could not be verified ({reason.verify_message}). "
                              "This Python has no certificate store: install certifi (pip install certifi) or, "
                              "with Python from python.org on macOS, run Install Certificates.command.")
    return TransportError(f"{what}: {error}")


def _now_iso() -> str:
    """The X-SS-Date format: ISO 8601 UTC with milliseconds, for example 2026-11-15T12:00:00.000Z."""
    now = datetime.now(timezone.utc)
    return now.strftime("%Y-%m-%dT%H:%M:%S.") + f"{now.microsecond // 1000:03d}Z"


def _ids(ids: Optional[Iterable[str]]) -> Optional[str]:
    """The ``id`` query value: your own aircraft's ids joined with commas, or None when there are none."""
    if ids is None:
        return None
    values = list(ids)
    if not values:
        return None
    if len(values) > MAX_TRAFFIC_IDS:
        raise ValueError(f"ids: at most {MAX_TRAFFIC_IDS} ids in one traffic query")
    for one in values:
        if not one or len(one) > 20 or not one.isascii() or not one.isprintable() or " " in one or "," in one:
            raise ValueError("ids: each id is 1 to 20 printable ASCII characters without spaces or commas")
    return ",".join(values)


def _traffic_and_advisories(answer: Dict[str, Any]) -> Tuple[List[TrafficItem], List[TrafficItem]]:
    """The aircraft and the advisories of an HTTPS answer. The API lists the advisories in ``advisories``; an
    older server lists them among the aircraft, so ``traffic`` is split by transponder type whatever the shape,
    and the app sees one shape."""
    traffic, misplaced = split_advisories(TrafficItem.from_json(t) for t in answer.get("traffic", []))
    advisories = [TrafficItem.from_json(a) for a in answer.get("advisories", [])] + misplaced
    return traffic, advisories


def _query(params: Dict[str, Any]) -> str:
    parts = []
    for name, value in params.items():
        if value is None:
            continue
        parts.append(f"{name}={urllib.parse.quote(str(value), safe=',.-')}")
    return "&".join(parts)


class Client:
    """A client for one API key.

    :param api_key: the key from the SafeSky Network Developer Portal, ``ssn_test_`` (sandbox) or ``ssn_live_``
        (production). The prefix picks the addresses.
    :param transport: ``"udp"`` (default, for devices in the air) or ``"https"`` (for servers), used by
        :meth:`send_position` unless a call says otherwise.
    :param udp_layout: ``"binary"`` (default, the smallest datagram) or ``"text"`` (readable, for debugging).
    :param base_url: overrides the HTTPS address, for example ``http://localhost:8090`` for a local API.
    :param udp_address: overrides the UDP address, a ``(host, port)`` tuple.
    :param timeout: seconds to wait for an HTTPS answer.
    :param udp_reply_timeout: seconds to wait for the UDP replies.
    :param max_retries: retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error.
    :param min_interval: seconds between two positions of the same aircraft. Faster positions are not sent.
    :param link_supervision: the parameters of link supervision (specification 4.8); the defaults are those of
        the specification.

    Every call blocks until it is done. One client may be shared by several threads: UDP sends are serialised,
    and a newer position of an aircraft replaces one still waiting.
    """

    def __init__(self, api_key: str, *, transport: str = "udp", udp_layout: str = "binary",
                 base_url: Optional[str] = None, udp_address: Optional[Tuple[str, int]] = None,
                 timeout: float = 10.0, udp_reply_timeout: float = 1.5, max_retries: int = 3,
                 min_interval: float = 1.0, link_supervision: Optional[LinkSupervisionOptions] = None):
        if not api_key or not (api_key.startswith("ssn_test_") or api_key.startswith("ssn_live_")):
            raise ValueError("api_key: a SafeSky Network API key starts with ssn_test_ or ssn_live_")
        if transport not in ("udp", "https"):
            raise ValueError("transport: udp or https")
        if udp_layout not in ("binary", "text"):
            raise ValueError("udp_layout: binary or text")
        addresses = SANDBOX if api_key.startswith("ssn_test_") else PRODUCTION
        self._key = api_key
        self.kid = _signing.derive_kid(api_key)
        self._http_key = _signing.derive_key(api_key, _signing.INFO_HTTP)
        self.base_url = (base_url or addresses["base_url"]).rstrip("/")
        self.udp_address = udp_address or addresses["udp"]
        self.transport = transport
        self.udp_layout = udp_layout
        self.timeout = timeout
        self.udp_reply_timeout = udp_reply_timeout
        self.max_retries = max_retries
        self.min_interval = min_interval
        self.link_supervision = link_supervision or LinkSupervisionOptions()
        self._last_sent: Dict[str, Tuple[float, int, List[TrafficItem], List[TrafficItem]]] = {}
        self._transport: Optional[UdpTransport] = None
        self._lock = threading.Lock()
        self._ssl = _ssl_context()
        self._link = LinkSupervisor(self.link_supervision)
        self._observer = LinkObserver()
        self._waiting: Dict[str, int] = {}
        self._tickets = 0
        self._waiting_lock = threading.Lock()
        # Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
        self._clock: Callable[[], float] = time.monotonic
        self._transport_factory: Callable[[Tuple[str, int]], UdpTransport] = DatagramTransport
        self._jitter: Callable[[float], float] = lambda up_to: random.random() * up_to if up_to > 0 else 0.0

    # ------------------------------------------------------------ public calls

    def send_position(self, position: Position, *, transport: Optional[str] = None, radius: Optional[int] = None,
                      altitude_delta: Optional[int] = None) -> SendResult:
        """Sends one position and returns the traffic around it.

        Over UDP, no answer is not an error: ``accepted`` is then None, ``link`` says how the link is doing, and
        the next position simply follows. A refusal raises :class:`RefusedError` on both transports. ``radius``
        and ``altitude_delta`` (metres) tune the traffic returned over HTTPS.
        """
        position = position.stamped()
        position.validate()
        transport = transport or self.transport
        skipped = self._skip(position)
        if skipped is not None:
            return SendResult(accepted=None, traffic=skipped[0], advisories=skipped[1], transport=transport,
                              skipped=True, link=self.link_status if transport == "udp" else None)
        if transport == "udp":
            result = self._send_udp(position)
        else:
            answer = self._request("POST", "/v1/positions", _query({"radius": radius, "altitude_delta": altitude_delta}),
                                   position.to_json())
            traffic, advisories = _traffic_and_advisories(answer)
            result = SendResult(accepted=bool(answer.get("accepted")), traffic=traffic, advisories=advisories,
                                transport="https")
        if not result.skipped:
            self._last_sent[position.id] = (self._clock(), position.last_update, result.traffic, result.advisories)
        return result

    # ------------------------------------------------------------ the link

    @property
    def link_status(self) -> LinkStatus:
        """The UDP link as the client sees it from the replies of the API (specification 4.8)."""
        return self._link.status(self._clock())

    def set_link_observer(self, observer: LinkObserver) -> None:
        """Registers what the app wants to hear: every change of :class:`LinkState`, and the rate limited
        offline warnings. Replaces the previous observer."""
        self._observer = observer

    def notify_network_changed(self, network: Optional[str] = None) -> None:
        """Tells the client that the network changed (a new cell, Wi-Fi to cellular, airplane mode off): the
        next send rebinds the socket first, whatever the backoff. Ignored during the startup grace.

        ``network`` identifies the network your platform reported (its handle, its name or its transport): the
        same network reported again is then ignored, so a platform that repeats its signal never rebinds a
        working socket. Without it every call counts."""
        self._link.note_network_changed(self._clock(), network)

    def _use_test_hooks(self, clock: Callable[[], float], transport_factory: Callable[[Tuple[str, int]], UdpTransport],
                        jitter: Callable[[float], float]) -> None:
        """The shared link scenarios inject the clock, the transport and the jitter here."""
        self._clock = clock
        self._transport_factory = transport_factory
        self._jitter = jitter

    def send_positions(self, positions: Iterable[Position]) -> BatchResult:
        """Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500.
        One refused position never fails the others: it is listed in ``refused`` with its index."""
        stamped = [p.stamped() for p in positions]
        for p in stamped:
            p.validate()
        accepted, refused = 0, []
        for start in range(0, len(stamped), MAX_BATCH):
            chunk = stamped[start:start + MAX_BATCH]
            answer = self._request("POST", "/v1/positions", "", [p.to_json() for p in chunk])
            accepted += int(answer.get("accepted_count", 0))
            for r in answer.get("refused", []):
                r = dict(r)
                r["index"] = start + int(r.get("index", 0))
                refused.append(r)
        return BatchResult(accepted_count=accepted, refused=refused)

    def get_traffic(self, latitude: float, longitude: float, radius: Optional[int] = None, *,
                    altitude_min: Optional[int] = None, altitude_max: Optional[int] = None,
                    ids: Optional[Iterable[str]] = None) -> TrafficResult:
        """The traffic around a point, ``radius`` in metres (the API applies its default and maximum).

        ``ids`` are the ids you publish your own aircraft under (one for an app, several for a batch, 50 at
        most): they stay out of the answer, as in the reply to a position.
        """
        query = _query({"lat": latitude, "lng": longitude, "radius": radius,
                        "altitude_min": altitude_min, "altitude_max": altitude_max, "id": _ids(ids)})
        return self._traffic(query)

    def get_traffic_in_box(self, min_latitude: float, min_longitude: float, max_latitude: float,
                           max_longitude: float, *, altitude_min: Optional[int] = None,
                           altitude_max: Optional[int] = None, ids: Optional[Iterable[str]] = None) -> TrafficResult:
        """The traffic in a bounding box (of any size); ``ids`` as in :meth:`get_traffic`."""
        bbox = f"{min_longitude},{min_latitude},{max_longitude},{max_latitude}"
        return self._traffic(_query({"bbox": bbox, "altitude_min": altitude_min, "altitude_max": altitude_max,
                                     "id": _ids(ids)}))

    def health(self) -> Dict[str, Any]:
        """The API's public health answer. Needs no signature."""
        req = urllib.request.Request(self.base_url + "/v1/network/health", headers={"User-Agent": USER_AGENT})
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self._ssl) as res:
                return json.loads(res.read().decode("utf-8"))
        except (urllib.error.URLError, socket.timeout, ConnectionError) as e:
            raise _transport_error("GET /v1/network/health", e) from None

    def close(self) -> None:
        """Closes the UDP socket. The client can still be used: a new socket is opened when needed."""
        with self._lock:
            if self._transport is not None:
                self._transport.close()
                self._transport = None

    def __enter__(self) -> "Client":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()

    # ------------------------------------------------------------ cadence

    def _skip(self, position: Position) -> Optional[Tuple[List[TrafficItem], List[TrafficItem]]]:
        """The last traffic and advisories when this position must not be sent: same aircraft less than
        ``min_interval`` ago, or a fix that is not newer than the last one sent (the API would drop both)."""
        last = self._last_sent.get(position.id)
        if last is None:
            return None
        sent_at, last_update, traffic, advisories = last
        if self._clock() - sent_at < self.min_interval or position.last_update <= last_update:
            logger.debug("position of %s not sent: less than %ss after the previous one", position.id,
                         self.min_interval)
            return traffic, advisories
        return None

    # ------------------------------------------------------------ HTTPS

    def _traffic(self, query: str) -> TrafficResult:
        answer = self._request("GET", "/v1/traffic", query, None)
        traffic, advisories = _traffic_and_advisories(answer)
        return TrafficResult(traffic=traffic, advisories=advisories, limits=answer.get("limits", {}))

    def _request(self, method: str, path: str, query: str, body: Any) -> Dict[str, Any]:
        raw = b"" if body is None else json.dumps(body, separators=(",", ":")).encode("utf-8")
        gzipped = len(raw) > GZIP_ABOVE_BYTES
        if gzipped:
            raw = gzip.compress(raw)
        parsed = urllib.parse.urlsplit(self.base_url)
        host = parsed.netloc
        url = self.base_url + path + ("?" + query if query else "")
        attempt = 0
        while True:
            # A new date and nonce for every attempt: a nonce is accepted once.
            date, nonce = _now_iso(), str(uuid.uuid4())
            canonical = _signing.canonical_request(method, path, query, host, date, nonce, raw)
            headers = {
                "Authorization": _signing.authorization_header(self.kid, _signing.sign_http(self._http_key, canonical)),
                "X-SS-Date": date, "X-SS-Nonce": nonce, "X-SS-Alg": _signing.ALGORITHM,
                "Accept": "application/json", "Accept-Encoding": "gzip", "User-Agent": USER_AGENT,
            }
            if body is not None:
                headers["Content-Type"] = "application/json"
            if gzipped:
                headers["Content-Encoding"] = "gzip"
            req = urllib.request.Request(url, data=raw if method == "POST" else None, headers=headers, method=method)
            try:
                with urllib.request.urlopen(req, timeout=self.timeout, context=self._ssl) as res:
                    return self._json(res.read(), res.headers.get("Content-Encoding"))
            except urllib.error.HTTPError as e:
                try:
                    answer = self._json(e.read(), e.headers.get("Content-Encoding"), tolerate=True)
                finally:
                    e.close()
                refusal = Refusal(status=e.code, reason=answer.get("reason", "http_" + str(e.code)),
                                  field=answer.get("field"), message=answer.get("message", e.reason or ""))
                if e.code == 429:
                    retry_after = self._retry_after(e.headers.get("Retry-After"))
                    if attempt >= self.max_retries:
                        raise RateLimitedError(refusal, retry_after) from None
                    wait = retry_after if retry_after is not None else self._backoff(attempt)
                    logger.info("rate limited (%s), waiting %.1fs as asked", refusal.reason, wait)
                    time.sleep(wait)
                elif e.code in (502, 503, 504):
                    # The API or its front door is unavailable: the message itself is not at fault.
                    if attempt >= self.max_retries:
                        raise TransportError(f"{method} {path}: {e.code} after {attempt + 1} attempts") from None
                    time.sleep(self._backoff(attempt))
                else:
                    # Other refusals are final: retrying the same message would be refused again.
                    raise RefusedError(refusal) from None
            except (urllib.error.URLError, socket.timeout, ConnectionError) as e:
                if isinstance(getattr(e, "reason", None), ssl.SSLCertVerificationError):
                    raise _transport_error(f"{method} {path}", e) from None  # retrying will not help
                if attempt >= self.max_retries:
                    raise _transport_error(f"{method} {path}", e) from None
                time.sleep(self._backoff(attempt))
            attempt += 1

    @staticmethod
    def _json(data: bytes, encoding: Optional[str], tolerate: bool = False) -> Dict[str, Any]:
        if encoding and "gzip" in encoding.lower():
            data = gzip.decompress(data)
        try:
            return json.loads(data.decode("utf-8")) if data else {}
        except ValueError:
            if tolerate:
                return {}
            raise

    @staticmethod
    def _retry_after(value: Optional[str]) -> Optional[float]:
        try:
            return min(max(float(value), 0.0), 300.0) if value is not None else None
        except ValueError:
            return None

    @staticmethod
    def _backoff(attempt: int) -> float:
        """1, 2, 4 seconds and so on, with jitter so that many devices do not retry together."""
        return min(2 ** attempt, 30) * (0.5 + random.random() / 2)

    # ------------------------------------------------------------ UDP

    def _send_udp(self, position: Position) -> SendResult:
        """One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
        aircraft replaces it (the older returns ``skipped``), so positions never pile up behind a slow link."""
        datagram = (_codec.binary_datagram(self._key, position) if self.udp_layout == "binary"
                    else _codec.text_datagram(self._key, position))
        with self._waiting_lock:
            self._tickets += 1
            ticket = self._tickets
            self._waiting[position.id] = ticket
        with self._lock:
            with self._waiting_lock:
                mine = self._waiting.get(position.id) == ticket
                if mine:
                    del self._waiting[position.id]
            if not mine:
                last = self._last_sent.get(position.id)
                return SendResult(accepted=None, traffic=last[2] if last else [], advisories=last[3] if last else [],
                                  transport="udp", skipped=True, link=self.link_status)
            self._link.note_send(self._clock())
            # A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
            if self._link.rebind_due(self._clock()) and not self._rebind():
                return self._unanswered()
            transport = self._open_if_needed()
            if transport is None:
                return self._unanswered()
            try:
                transport.drain()
                transport.send(datagram)
            except Exception as e:  # noqa: BLE001 - classified below
                failure = UdpTransportFailure.classify(e)
                if failure.is_offline:
                    self._warn(failure.message)
                    return self._unanswered()
                if failure.is_dead_socket:
                    # The socket itself is gone (the system closed it): a fresh one at once, outside the backoff.
                    # This send counts as unanswered; the next one goes out on the new socket.
                    self._warn(failure.message)
                    self._replace_transport()
                    return self._unanswered(recover=False)
                raise TransportError(f"UDP {self.udp_address[0]}:{self.udp_address[1]}: {failure.message}") from e
            replies: Dict[int, _codec.Reply] = {}
            total = None
            deadline = self._clock() + self.udp_reply_timeout
            while total is None or len(replies) < total:
                remaining = deadline - self._clock()
                if remaining <= 0:
                    break
                try:
                    data = transport.receive(remaining)
                except OSError as e:
                    logger.debug("UDP receive failed: %s", e)
                    data = None
                if data is None:
                    break
                try:
                    reply = _codec.decode_reply(data)
                except (ValueError, IndexError):
                    logger.debug("ignored a datagram that is not a reply")
                    continue
                if reply.refusal is not None:
                    # A refusal is a reply: the link works. A revoked key is told apart for the app.
                    self._changed(self._link.note_reply(self._clock(), key_revoked=reply.refusal.reason == "key_revoked"))
                    raise RefusedError(reply.refusal)
                replies[reply.index] = reply
                total = reply.total
            if not replies:
                return self._unanswered()
            self._changed(self._link.note_reply(self._clock()))
            # The datagrams carry the advisories among the aircraft: the app sees them apart, as over HTTPS.
            traffic, advisories = split_advisories(item for i in sorted(replies) for item in replies[i].items)
            return SendResult(accepted=True, traffic=traffic, advisories=advisories, transport="udp",
                              link=self.link_status)

    def _unanswered(self, recover: bool = True) -> SendResult:
        """The outcome of a send that got no reply: counted, never an error. When this unanswered send is the
        one that makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away,
        so the next position goes out on a fresh one without waiting for another send. Called under the lock."""
        self._changed(self._link.note_unanswered(self._clock()))
        if recover and self._link.rebind_due(self._clock()):
            self._rebind()
        return SendResult(accepted=None, traffic=[], transport="udp", link=self.link_status)

    def _rebind(self) -> bool:
        """A rebind decided by the supervisor: counted for the backoff, then the flow is replaced."""
        self._link.note_rebind(self._clock(), self._jitter(self.link_supervision.rebind_jitter))
        return self._replace_transport()

    def _replace_transport(self) -> bool:
        """Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new."""
        if self._transport is not None:
            self._transport.close()
            self._transport = None
        return self._open_if_needed() is not None

    def _open_if_needed(self) -> Optional[UdpTransport]:
        """The current flow, or a new one when there is none. An open that fails or overruns the rebind limit
        leaves no flow: the send counts as unanswered and the next attempt follows the backoff."""
        if self._transport is not None:
            return self._transport
        factory, address = self._transport_factory, self.udp_address
        opened = open_within(self.link_supervision.rebind_timeout, lambda: factory(address),
                             lambda failure: self._warn(failure.message))
        self._transport = opened
        return opened

    def _changed(self, state: Optional[LinkState]) -> None:
        if state is not None and self._observer.state_changed is not None:
            self._observer.state_changed(state)

    def _warn(self, message: str) -> None:
        if self._link.should_warn(self._clock()):
            logger.warning(message)
            if self._observer.warning is not None:
                self._observer.warning(message)
