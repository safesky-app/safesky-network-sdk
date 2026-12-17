package app.safesky.network;

import java.util.Collections;
import java.util.List;

/**
 * The outcome of {@link SafeSkyNetworkClient#sendPosition(Position)}.
 *
 * <p>{@link #accepted()} is {@code true} when the API took the position, {@code null} when no answer came back
 * over UDP (the datagram or its reply was lost, or the API dropped a position sent too fast). {@link #skipped()}
 * is {@code true} when the library did not send at all because the same aircraft was sent less than the minimum
 * interval ago, or a newer position of the same aircraft replaced this one while it waited; {@link #traffic()} and
 * {@link #advisories()} then repeat the last ones received for it. {@link #link()} is the UDP link as the client
 * sees it after this send ({@code null} over HTTPS).
 *
 * <p>{@link #traffic()} holds aircraft only, nearest first. {@link #advisories()} holds the advisories around the
 * position (activities announced in an area, most often drone operations, API specification 4.9), nearest first,
 * empty when there is none: over HTTPS with their {@link TrafficItem#advisory()}, over UDP without it, whichever
 * way the answer came.
 */
public final class SendResult {

    private final Boolean accepted;
    private final List<TrafficItem> traffic;
    private final List<TrafficItem> advisories;
    private final Transport transport;
    private final boolean skipped;
    private final LinkStatus link;

    SendResult(Boolean accepted, List<TrafficItem> traffic, Transport transport, boolean skipped) {
        this(accepted, traffic, null, transport, skipped, null);
    }

    SendResult(Boolean accepted, List<TrafficItem> traffic, Transport transport, boolean skipped, LinkStatus link) {
        this(accepted, traffic, null, transport, skipped, link);
    }

    SendResult(Boolean accepted, List<TrafficItem> traffic, List<TrafficItem> advisories, Transport transport,
               boolean skipped, LinkStatus link) {
        this.accepted = accepted;
        this.traffic = traffic == null ? Collections.emptyList() : Collections.unmodifiableList(traffic);
        this.advisories = advisories == null ? Collections.emptyList() : Collections.unmodifiableList(advisories);
        this.transport = transport;
        this.skipped = skipped;
        this.link = link;
    }

    /** The UDP link after this send (API specification 4.8), {@code null} over HTTPS. */
    public LinkStatus link() {
        return link;
    }

    /** {@code true} when the API took the position, {@code null} when no UDP answer came back. */
    public Boolean accepted() {
        return accepted;
    }

    /** Whether an answer came back, that is {@code accepted() != null}. */
    public boolean answered() {
        return accepted != null;
    }

    /** The aircraft around the position, nearest first. Never an advisory. */
    public List<TrafficItem> traffic() {
        return traffic;
    }

    /** The advisories around the position, nearest first; empty when there is none. */
    public List<TrafficItem> advisories() {
        return advisories;
    }

    public Transport transport() {
        return transport;
    }

    /** {@code true} when the library did not send, because of the cadence of one position per second. */
    public boolean skipped() {
        return skipped;
    }

    @Override
    public String toString() {
        return "SendResult{accepted=" + accepted + ", traffic=" + traffic.size() + " aircraft, advisories="
                + advisories.size() + ", transport=" + transport + ", skipped=" + skipped
                + (link == null ? "" : ", link=" + link.state()) + "}";
    }
}
