package app.safesky.network;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The state machine of link supervision (API specification 4.8). Times are a monotonic clock in nanoseconds.
 * Thread safe.
 *
 * <p>The only proof the link works is a reply from the server. Five seconds without a reply (since the last reply
 * or, before any reply, since the first send), noticed at an unanswered send, make the link lost and rebind the
 * socket (close, resolve the host again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
 * reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
 * counted. The client owns one supervisor and drives it at every send.
 */
final class LinkSupervisor {

    final LinkSupervisionOptions options;
    private LinkState state = LinkState.CONNECTING;
    private int unanswered;
    private int rebinds;
    private Long lastReplyAt;
    private Long nextRebindAt;
    private Long firstSendAt;
    private boolean rebindRequested;
    private Long lastWarningAt;
    private String lastNetworkId;

    LinkSupervisor(LinkSupervisionOptions options) {
        this.options = options;
    }

    /** Marks a send about to go; the startup grace counts from the first one. */
    synchronized void noteSend(long now) {
        if (firstSendAt == null) {
            firstSendAt = now;
        }
    }

    /**
     * Whether the socket must be rebound now: a platform signal asked for it, or the link is lost (the silence
     * reached {@link LinkSupervisionOptions#silenceBeforeRebind()}) and the backoff allows another attempt.
     */
    synchronized boolean rebindDue(long now) {
        if (rebindRequested) {
            return true;
        }
        if (state != LinkState.LOST) {
            return false;
        }
        return nextRebindAt == null || now - nextRebindAt >= 0;
    }

    /** Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s... */
    synchronized void noteRebind(long now, double jitterSeconds) {
        rebindRequested = false;
        rebinds += 1;
        double base = Math.min(options.minRebindInterval().toNanos() / 1e9 * Math.pow(2, rebinds - 1),
                options.maxRebindInterval().toNanos() / 1e9);
        nextRebindAt = now + (long) (Math.max(base + jitterSeconds, 0) * 1e9);
    }

    /** A reply came back: the link works. Returns the new state when it changed, else {@code null}. */
    synchronized LinkState noteReply(long now, boolean keyRevoked) {
        unanswered = 0;
        rebinds = 0;
        nextRebindAt = null;
        rebindRequested = false;
        lastReplyAt = now;
        return transition(keyRevoked ? LinkState.KEY_REVOKED : LinkState.CONNECTED);
    }

    /**
     * A send got no reply (or could not leave). The silence is the time since the last reply or, before any reply,
     * since the first send: at {@link LinkSupervisionOptions#silenceBeforeRebind()} or more the link is lost, under
     * it degraded. The count of unanswered sends is kept for the app; it no longer decides. Returns the new state
     * when it changed, else {@code null}.
     */
    synchronized LinkState noteUnanswered(long now) {
        unanswered += 1;
        Long since = lastReplyAt != null ? lastReplyAt : firstSendAt;
        long silence = since == null ? 0L : now - since;
        if (silence >= options.silenceBeforeRebind().toNanos()) {
            return transition(LinkState.LOST);
        }
        // Before the first reply the client is still connecting, not degraded.
        if (lastReplyAt == null && state == LinkState.CONNECTING) {
            return null;
        }
        return transition(LinkState.DEGRADED);
    }

    /**
     * The platform says the network changed. Ignored during the startup grace and before the first send, and when
     * {@code networkId} names the network of the previous signal that carried one (the same network reported again,
     * as Android does at every change of its capabilities). {@code networkId} may be {@code null}: every such call
     * counts. Returns whether it was taken into account.
     */
    synchronized boolean noteNetworkChanged(long now, String networkId) {
        if (networkId != null) {
            // The identity is recorded even during the grace: the same network reported later is still a repeat.
            if (networkId.equals(lastNetworkId)) {
                return false;
            }
            lastNetworkId = networkId;
        }
        if (firstSendAt == null || now - firstSendAt < options.startupGrace().toNanos()) {
            return false;
        }
        rebinds = 0;
        nextRebindAt = null;
        rebindRequested = true;
        return true;
    }

    /** Whether an offline warning may be emitted now (one per offlineWarningInterval). */
    synchronized boolean shouldWarn(long now) {
        if (lastWarningAt != null && now - lastWarningAt < options.offlineWarningInterval().toNanos()) {
            return false;
        }
        lastWarningAt = now;
        return true;
    }

    synchronized LinkStatus status(long now) {
        return new LinkStatus(state, unanswered, rebinds,
                lastReplyAt == null ? null : Duration.ofNanos(now - lastReplyAt));
    }

    private LinkState transition(LinkState next) {
        if (next == state) {
            return null;
        }
        state = next;
        return next;
    }

    /**
     * Opens a transport within {@code limit} on a helper thread, because resolving the host can block for long on
     * a device without coverage. Returns {@code null} when the open failed or overran; a transport that opens after
     * the limit is closed, never leaked.
     */
    static UdpTransport openWithin(Duration limit, Supplier<UdpTransport> factory,
                                   Consumer<UdpTransportFailure> onFailure) {
        Object lock = new Object();
        UdpTransport[] opened = new UdpTransport[1];
        IOException[] failure = new IOException[1];
        boolean[] abandoned = new boolean[1];
        CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                UdpTransport transport = factory.get();
                transport.open();
                synchronized (lock) {
                    if (abandoned[0]) {
                        transport.close();
                    } else {
                        opened[0] = transport;
                    }
                }
            } catch (IOException e) {
                synchronized (lock) {
                    failure[0] = e;
                }
            } catch (RuntimeException e) {
                synchronized (lock) {
                    failure[0] = new IOException(e.toString(), e);
                }
            } finally {
                done.countDown();
            }
        }, "safesky-network-open");
        worker.setDaemon(true);
        worker.start();
        boolean inTime;
        try {
            inTime = done.await(Math.max(1L, limit.toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            inTime = false;
        }
        synchronized (lock) {
            if (!inTime) {
                abandoned[0] = true;
                onFailure.accept(new UdpTransportFailure(UdpTransportFailure.Kind.OFFLINE,
                        "UDP: no network path to the API after " + limit.toMillis() / 1000.0 + " s"));
                return null;
            }
            if (failure[0] != null) {
                onFailure.accept(UdpTransportFailure.classify(failure[0]));
                return null;
            }
            return opened[0];
        }
    }
}
