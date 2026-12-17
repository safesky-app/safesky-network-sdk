package app.safesky.network;

import java.time.Duration;

/** The link as the client sees it: the state and the counters behind it (API specification 4.8). */
public final class LinkStatus {

    private final LinkState state;
    private final int unansweredSends;
    private final int rebinds;
    private final Duration sinceLastReply;

    LinkStatus(LinkState state, int unansweredSends, int rebinds, Duration sinceLastReply) {
        this.state = state;
        this.unansweredSends = unansweredSends;
        this.rebinds = rebinds;
        this.sinceLastReply = sinceLastReply;
    }

    public LinkState state() {
        return state;
    }

    /** Consecutive sends without a reply. */
    public int unansweredSends() {
        return unansweredSends;
    }

    /** Rebinds of the socket since the last reply. */
    public int rebinds() {
        return rebinds;
    }

    /** Time since the last reply, {@code null} before the first one. */
    public Duration sinceLastReply() {
        return sinceLastReply;
    }

    @Override
    public String toString() {
        return "LinkStatus{state=" + state + ", unansweredSends=" + unansweredSends + ", rebinds=" + rebinds
                + ", sinceLastReply=" + sinceLastReply + "}";
    }
}
