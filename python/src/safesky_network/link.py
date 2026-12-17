"""Link supervision (API specification 4.8): keeps the UDP link alive in flight.

The only proof the link works is a reply from the server. Five seconds without a reply (since the last reply or,
before any reply, since the first send), noticed at an unanswered send, rebind the socket (close, resolve the host
again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
counted. The app reads the state instead of catching a stream of errors.

:class:`LinkSupervisor` is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
``sdk/README.md`` run deterministically. The client owns one and drives it at every send.
"""

from __future__ import annotations

import errno
import socket
import threading
from dataclasses import dataclass
from enum import Enum
from typing import Callable, Optional, Tuple

__all__ = ["LinkState", "LinkStatus", "LinkSupervisionOptions", "LinkObserver"]


class LinkState(str, Enum):
    """The state of the UDP link, as the client sees it from the replies of the API."""

    #: No reply yet since the client started.
    CONNECTING = "connecting"
    #: The last send was answered.
    CONNECTED = "connected"
    #: Sends went unanswered, under five seconds of silence since the last reply.
    DEGRADED = "degraded"
    #: Five seconds without a reply; the client rebinds the socket with a backoff.
    LOST = "lost"
    #: The API answered that the key is revoked or suspended: the link works, the key does not. Replace the key
    #: in the SafeSky Network Developer Portal.
    KEY_REVOKED = "key_revoked"


@dataclass
class LinkStatus:
    """The link as the client sees it: the state and the counters behind it."""

    state: LinkState
    #: Consecutive sends without a reply.
    unanswered_sends: int = 0
    #: Rebinds of the socket since the last reply.
    rebinds: int = 0
    #: Seconds since the last reply, None before the first one.
    seconds_since_last_reply: Optional[float] = None


@dataclass(frozen=True)
class LinkSupervisionOptions:
    """The parameters of link supervision. The defaults are those of the specification, identical in every
    library; change them only with a reason (a device that needs a shorter reply wait, a test)."""

    #: Seconds without a reply (since the last reply or, before any reply, since the first send) after which an
    #: unanswered send makes the link lost and rebinds the socket.
    silence_before_rebind: float = 5.0
    #: Seconds between the first rebind and the next one; doubles up to ``max_rebind_interval``.
    min_rebind_interval: float = 5.0
    #: Cap of the seconds between two rebinds.
    max_rebind_interval: float = 30.0
    #: Random seconds added to each interval, so that many devices do not rebind together.
    rebind_jitter: float = 1.0
    #: Seconds a rebind (resolving the host and binding) may take before it counts as failed.
    rebind_timeout: float = 10.0
    #: Seconds after the first send during which :meth:`Client.notify_network_changed` is ignored.
    startup_grace: float = 3.0
    #: Seconds between two offline warnings.
    offline_warning_interval: float = 30.0


@dataclass
class LinkObserver:
    """What the app wants to hear from the link: every state change, and the rate limited offline warnings.
    Both are called on the thread that sends."""

    state_changed: Optional[Callable[[LinkState], None]] = None
    warning: Optional[Callable[[str], None]] = None


_OFFLINE_ERRNOS = {
    errno.ENETUNREACH, errno.ENETDOWN, errno.EHOSTUNREACH, errno.EHOSTDOWN, errno.EADDRNOTAVAIL, errno.ECONNREFUSED,
    errno.ECONNRESET, errno.EPERM, errno.ETIMEDOUT, errno.EAGAIN,
}
_DEAD_ERRNOS = {errno.EBADF, errno.ENOTCONN, errno.EPIPE, errno.ECANCELED, errno.ENOTSOCK}
_OFFLINE_TEXT = ("network is unreachable", "network is down", "no route to host", "host is down",
                 "assign requested address", "connection refused", "connection reset", "operation not permitted",
                 "timed out", "resource temporarily unavailable", "name or service not known", "nodename nor servname",
                 "temporary failure in name resolution")
_DEAD_TEXT = ("bad file descriptor", "socket is closed", "socket closed", "not connected", "broken pipe", "canceled",
              "cancelled", "not a socket")


class UdpTransportFailure(Exception):
    """How a UDP transport failed, in the three classes of the specification: ``offline`` (quiet, counts as
    unanswered), ``dead_socket`` (rebind at once) or ``other`` (raised to the caller)."""

    def __init__(self, kind: str, message: str):
        super().__init__(message)
        self.kind = kind
        self.message = message

    @property
    def is_offline(self) -> bool:
        return self.kind == "offline"

    @property
    def is_dead_socket(self) -> bool:
        return self.kind == "dead_socket"

    @staticmethod
    def classify(error: BaseException) -> "UdpTransportFailure":
        """The three classes of the specification, from the platform's errors: the errno first, the text of the
        message when there is none."""
        if isinstance(error, UdpTransportFailure):
            return error
        text = f"UDP: {error}"
        if isinstance(error, (socket.gaierror, socket.timeout, TimeoutError)):
            return UdpTransportFailure("offline", text)
        code = getattr(error, "errno", None)
        if code in _OFFLINE_ERRNOS:
            return UdpTransportFailure("offline", text)
        if code in _DEAD_ERRNOS:
            return UdpTransportFailure("dead_socket", text)
        lower = str(error).lower()
        if any(t in lower for t in _OFFLINE_TEXT):
            return UdpTransportFailure("offline", text)
        if any(t in lower for t in _DEAD_TEXT):
            return UdpTransportFailure("dead_socket", text)
        return UdpTransportFailure("other", text)


class UdpTransport:
    """One UDP flow to the API. :class:`DatagramTransport` is the real one; tests inject a fake."""

    def open(self) -> None:
        """Resolves the host and binds a socket on a new local port. Raises an :class:`OSError`."""
        raise NotImplementedError

    def send(self, datagram: bytes) -> None:
        """Sends one datagram. Raises, classified by :meth:`UdpTransportFailure.classify`."""
        raise NotImplementedError

    def receive(self, timeout: float) -> Optional[bytes]:
        """The next datagram received, or None when none came within ``timeout`` seconds."""
        raise NotImplementedError

    def drain(self) -> None:
        """Drops late replies to an earlier datagram."""
        raise NotImplementedError

    def close(self) -> None:
        raise NotImplementedError


class DatagramTransport(UdpTransport):
    """The real transport: a datagram socket on an ephemeral port, the host resolved at :meth:`open`."""

    def __init__(self, address: Tuple[str, int]):
        self._address = address
        self._socket: Optional[socket.socket] = None
        self._target: Optional[Tuple[str, int]] = None

    def open(self) -> None:
        host, port = self._address
        # Resolved at every open: a rebind after a network change never reuses a stale address.
        family, _, _, _, target = socket.getaddrinfo(host, port, type=socket.SOCK_DGRAM)[0]
        self._socket = socket.socket(family, socket.SOCK_DGRAM)
        self._target = target[:2]

    def send(self, datagram: bytes) -> None:
        if self._socket is None or self._target is None:
            raise UdpTransportFailure("dead_socket", "UDP: the socket is closed")
        self._socket.sendto(datagram, self._target)

    def receive(self, timeout: float) -> Optional[bytes]:
        if self._socket is None:
            raise UdpTransportFailure("dead_socket", "UDP: the socket is closed")
        self._socket.settimeout(max(timeout, 0.001))
        try:
            data, _ = self._socket.recvfrom(65535)
            return data
        except socket.timeout:
            return None

    def drain(self) -> None:
        sock = self._socket
        if sock is None:
            return
        sock.setblocking(False)
        try:
            while True:
                sock.recvfrom(65535)
        except (BlockingIOError, OSError):
            pass
        finally:
            sock.setblocking(True)

    def close(self) -> None:
        if self._socket is not None:
            self._socket.close()
        self._socket = None
        self._target = None


def open_within(limit: float, factory: Callable[[], UdpTransport],
                on_failure: Callable[[UdpTransportFailure], None]) -> Optional[UdpTransport]:
    """Opens a transport within ``limit`` seconds on a helper thread, because resolving the host can block for
    long on a device without coverage. Returns None when the open failed or overran; a transport that opens
    after the limit is closed, never leaked."""
    lock = threading.Lock()
    done = threading.Event()
    state = {"opened": None, "failure": None, "abandoned": False}

    def worker() -> None:
        try:
            transport = factory()
            transport.open()
            with lock:
                if state["abandoned"]:
                    transport.close()
                else:
                    state["opened"] = transport
        except Exception as e:  # noqa: BLE001 - every failure of an open is reported, none escapes the thread
            with lock:
                state["failure"] = e
        finally:
            done.set()

    threading.Thread(target=worker, name="safesky-network-open", daemon=True).start()
    in_time = done.wait(max(limit, 0.001))
    with lock:
        if not in_time:
            state["abandoned"] = True
            on_failure(UdpTransportFailure("offline", f"UDP: no network path to the API after {limit} s"))
            return None
        failure = state["failure"]
        if failure is not None:
            on_failure(UdpTransportFailure.classify(failure))
            return None
        return state["opened"]


class LinkSupervisor:
    """The state machine of link supervision. Times are a monotonic clock in seconds. Thread safe."""

    def __init__(self, options: LinkSupervisionOptions):
        self.options = options
        self.state = LinkState.CONNECTING
        self.unanswered = 0
        self.rebinds = 0
        self.last_reply_at: Optional[float] = None
        self._next_rebind_at: Optional[float] = None
        self._first_send_at: Optional[float] = None
        self._rebind_requested = False
        self._last_network: Optional[str] = None
        self._last_warning_at: Optional[float] = None
        self._lock = threading.Lock()

    def note_send(self, now: float) -> None:
        """Marks a send about to go; the startup grace counts from the first one."""
        with self._lock:
            if self._first_send_at is None:
                self._first_send_at = now

    def rebind_due(self, now: float) -> bool:
        """Whether the socket must be rebound now: a platform signal asked for it, or the link is lost and the
        backoff allows another attempt."""
        with self._lock:
            if self._rebind_requested:
                return True
            if self.state != LinkState.LOST:
                return False
            return self._next_rebind_at is None or now >= self._next_rebind_at

    def note_rebind(self, now: float, jitter: float) -> None:
        """Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and
        so on, plus ``jitter`` seconds."""
        with self._lock:
            self._rebind_requested = False
            self.rebinds += 1
            base = min(self.options.min_rebind_interval * 2 ** (self.rebinds - 1), self.options.max_rebind_interval)
            self._next_rebind_at = now + max(base + jitter, 0.0)

    def note_reply(self, now: float, key_revoked: bool = False) -> Optional[LinkState]:
        """A reply came back: the link works. Returns the new state when it changed."""
        with self._lock:
            self.unanswered = 0
            self.rebinds = 0
            self._next_rebind_at = None
            self._rebind_requested = False
            self.last_reply_at = now
            return self._transition(LinkState.KEY_REVOKED if key_revoked else LinkState.CONNECTED)

    def note_unanswered(self, now: float) -> Optional[LinkState]:
        """A send got no reply (or could not leave). The silence is the time since the last reply (before any
        reply, since the first send); at five seconds of it the link is lost. Returns the new state when it
        changed."""
        with self._lock:
            self.unanswered += 1
            since = self.last_reply_at if self.last_reply_at is not None else self._first_send_at
            silence = 0.0 if since is None else now - since
            if silence >= self.options.silence_before_rebind:
                return self._transition(LinkState.LOST)
            # Before the first reply the client is still connecting, not degraded.
            if self.last_reply_at is None and self.state == LinkState.CONNECTING:
                return None
            return self._transition(LinkState.DEGRADED)

    def note_network_changed(self, now: float, network: Optional[str] = None) -> bool:
        """The platform says the network changed. Ignored during the startup grace and before the first send, and
        when ``network`` names the network of the previous signal (the same network reported again). Returns
        whether it was taken into account."""
        with self._lock:
            if network is not None:
                # The identity is recorded even during the grace: the same network reported later is a repeat.
                if network == self._last_network:
                    return False
                self._last_network = network
            if self._first_send_at is None or now - self._first_send_at < self.options.startup_grace:
                return False
            self.rebinds = 0
            self._next_rebind_at = None
            self._rebind_requested = True
            return True

    def should_warn(self, now: float) -> bool:
        """Whether an offline warning may be emitted now (one per ``offline_warning_interval``)."""
        with self._lock:
            last = self._last_warning_at
            if last is not None and now - last < self.options.offline_warning_interval:
                return False
            self._last_warning_at = now
            return True

    def status(self, now: float) -> LinkStatus:
        with self._lock:
            since = None if self.last_reply_at is None else now - self.last_reply_at
            return LinkStatus(self.state, self.unanswered, self.rebinds, since)

    def _transition(self, new: LinkState) -> Optional[LinkState]:
        if new == self.state:
            return None
        self.state = new
        return new
