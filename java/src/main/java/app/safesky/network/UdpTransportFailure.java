package app.safesky.network;

import java.io.IOException;
import java.net.NoRouteToHostException;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** How a UDP transport failed, in the three classes of the specification (4.8). */
final class UdpTransportFailure extends IOException {

    private static final long serialVersionUID = 1L;

    enum Kind {
        /** No network can carry the datagram now: quiet, counts as unanswered. */
        OFFLINE,
        /** The socket itself is gone (the system closed it): rebind at once. */
        DEAD_SOCKET,
        /** Anything else: raised to the caller. */
        OTHER
    }

    private static final List<String> OFFLINE = Arrays.asList(
            "network is unreachable", "enetunreach", "network is down", "enetdown", "no route to host",
            "ehostunreach", "host is down", "ehostdown", "cannot assign requested address", "eaddrnotavail",
            "connection refused", "econnrefused", "connection reset", "econnreset", "operation not permitted",
            "eperm", "timed out", "etimedout", "eagain", "resource temporarily unavailable");
    private static final List<String> DEAD = Arrays.asList(
            "socket is closed", "socket closed", "bad file descriptor", "ebadf", "socket is not connected",
            "not connected", "enotconn", "broken pipe", "epipe", "ecanceled", "enotsock");

    final Kind kind;

    UdpTransportFailure(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    boolean isOffline() {
        return kind == Kind.OFFLINE;
    }

    boolean isDeadSocket() {
        return kind == Kind.DEAD_SOCKET;
    }

    /**
     * The three classes of the specification, from the platform's exceptions. The JVM gives no errno, so the
     * text of the message decides (Android writes the errno name in it, for example {@code sendto failed:
     * ENETUNREACH}).
     */
    static UdpTransportFailure classify(IOException e) {
        if (e instanceof UdpTransportFailure) {
            return (UdpTransportFailure) e;
        }
        String text = "UDP: " + e;
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        if (e instanceof PortUnreachableException || e instanceof UnknownHostException
                || e instanceof NoRouteToHostException || e instanceof SocketTimeoutException) {
            return new UdpTransportFailure(Kind.OFFLINE, text);
        }
        for (String s : OFFLINE) {
            if (m.contains(s)) {
                return new UdpTransportFailure(Kind.OFFLINE, text);
            }
        }
        for (String s : DEAD) {
            if (m.contains(s)) {
                return new UdpTransportFailure(Kind.DEAD_SOCKET, text);
            }
        }
        return new UdpTransportFailure(Kind.OTHER, text);
    }
}
