package app.safesky.network;

import java.time.Duration;
import java.util.Objects;

/**
 * The parameters of link supervision (API specification 4.8). The defaults are those of the specification,
 * identical in every library; change them only with a reason (a device that needs a shorter reply wait, a test).
 *
 * <pre>{@code
 * LinkSupervisionOptions.defaults().withRebindTimeout(Duration.ofSeconds(1))
 * }</pre>
 */
public final class LinkSupervisionOptions {

    private final Duration silenceBeforeRebind;
    private final Duration minRebindInterval;
    private final Duration maxRebindInterval;
    private final Duration rebindJitter;
    private final Duration rebindTimeout;
    private final Duration startupGrace;
    private final Duration offlineWarningInterval;

    private LinkSupervisionOptions(Duration silenceBeforeRebind, Duration minRebindInterval,
                                   Duration maxRebindInterval, Duration rebindJitter, Duration rebindTimeout,
                                   Duration startupGrace, Duration offlineWarningInterval) {
        this.silenceBeforeRebind = nonNegative(silenceBeforeRebind, "silenceBeforeRebind");
        this.minRebindInterval = nonNegative(minRebindInterval, "minRebindInterval");
        this.maxRebindInterval = nonNegative(maxRebindInterval, "maxRebindInterval");
        if (maxRebindInterval.compareTo(minRebindInterval) < 0) {
            throw new IllegalArgumentException("maxRebindInterval: at least minRebindInterval");
        }
        this.rebindJitter = nonNegative(rebindJitter, "rebindJitter");
        this.rebindTimeout = nonNegative(rebindTimeout, "rebindTimeout");
        this.startupGrace = nonNegative(startupGrace, "startupGrace");
        this.offlineWarningInterval = nonNegative(offlineWarningInterval, "offlineWarningInterval");
    }

    private static Duration nonNegative(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative()) {
            throw new IllegalArgumentException(name + ": 0 or more");
        }
        return d;
    }

    /** The values of the specification. */
    public static LinkSupervisionOptions defaults() {
        return new LinkSupervisionOptions(Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30),
                Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(3), Duration.ofSeconds(30));
    }

    /**
     * Silence (time since the last reply or, before any reply, since the first send) at which an unanswered send
     * makes the link lost and rebinds the socket. 5 s by default, the SafeSky app's own value.
     */
    public Duration silenceBeforeRebind() {
        return silenceBeforeRebind;
    }

    /** Time between the first rebind and the next one; doubles up to {@link #maxRebindInterval()}. 5 s. */
    public Duration minRebindInterval() {
        return minRebindInterval;
    }

    /** Cap of the time between two rebinds. 30 s by default. */
    public Duration maxRebindInterval() {
        return maxRebindInterval;
    }

    /** Random time added to each interval, so that many devices do not rebind together. 1 s by default. */
    public Duration rebindJitter() {
        return rebindJitter;
    }

    /** How long a rebind (resolving the host and binding) may take before it counts as failed. 10 s by default. */
    public Duration rebindTimeout() {
        return rebindTimeout;
    }

    /** Time after the first send during which {@code notifyNetworkChanged()} is ignored. 3 s by default. */
    public Duration startupGrace() {
        return startupGrace;
    }

    /** Time between two offline warnings. 30 s by default. */
    public Duration offlineWarningInterval() {
        return offlineWarningInterval;
    }

    public LinkSupervisionOptions withSilenceBeforeRebind(Duration value) {
        return new LinkSupervisionOptions(value, minRebindInterval, maxRebindInterval, rebindJitter, rebindTimeout,
                startupGrace, offlineWarningInterval);
    }

    public LinkSupervisionOptions withRebindIntervals(Duration min, Duration max) {
        return new LinkSupervisionOptions(silenceBeforeRebind,min, max, rebindJitter, rebindTimeout, startupGrace,
                offlineWarningInterval);
    }

    public LinkSupervisionOptions withRebindJitter(Duration value) {
        return new LinkSupervisionOptions(silenceBeforeRebind,minRebindInterval, maxRebindInterval, value,
                rebindTimeout, startupGrace, offlineWarningInterval);
    }

    public LinkSupervisionOptions withRebindTimeout(Duration value) {
        return new LinkSupervisionOptions(silenceBeforeRebind,minRebindInterval, maxRebindInterval, rebindJitter,
                value, startupGrace, offlineWarningInterval);
    }

    public LinkSupervisionOptions withStartupGrace(Duration value) {
        return new LinkSupervisionOptions(silenceBeforeRebind,minRebindInterval, maxRebindInterval, rebindJitter,
                rebindTimeout, value, offlineWarningInterval);
    }

    public LinkSupervisionOptions withOfflineWarningInterval(Duration value) {
        return new LinkSupervisionOptions(silenceBeforeRebind,minRebindInterval, maxRebindInterval, rebindJitter,
                rebindTimeout, startupGrace, value);
    }

    @Override
    public String toString() {
        return "LinkSupervisionOptions{silenceBeforeRebind=" + silenceBeforeRebind + ", minRebindInterval="
                + minRebindInterval + ", maxRebindInterval=" + maxRebindInterval + ", rebindJitter=" + rebindJitter
                + ", rebindTimeout=" + rebindTimeout + ", startupGrace=" + startupGrace + ", offlineWarningInterval="
                + offlineWarningInterval + "}";
    }
}
