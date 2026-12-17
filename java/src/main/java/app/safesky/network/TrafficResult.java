package app.safesky.network;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The outcome of {@link SafeSkyNetworkClient#getTraffic(double, double)}: the aircraft ({@link #traffic()}), the
 * advisories around the point or in the box ({@link #advisories()}, activities announced in an area, with their
 * {@link TrafficItem#advisory()}; empty when there is none), and the limits the API applied (for example
 * {@code radius}, {@code max_radius}, {@code max_aircraft}).
 */
public final class TrafficResult {

    private final List<TrafficItem> traffic;
    private final List<TrafficItem> advisories;
    private final Map<String, Object> limits;

    TrafficResult(List<TrafficItem> traffic, Map<String, Object> limits) {
        this(traffic, Collections.emptyList(), limits);
    }

    TrafficResult(List<TrafficItem> traffic, List<TrafficItem> advisories, Map<String, Object> limits) {
        this.traffic = Collections.unmodifiableList(traffic);
        this.advisories = Collections.unmodifiableList(advisories);
        this.limits = Collections.unmodifiableMap(limits);
    }

    /** The aircraft, nearest first. Never an advisory. */
    public List<TrafficItem> traffic() {
        return traffic;
    }

    /** The advisories, nearest first; empty when there is none. */
    public List<TrafficItem> advisories() {
        return advisories;
    }

    /** The limits as the API wrote them: integers are {@code Long}, other numbers {@code Double}. */
    public Map<String, Object> limits() {
        return limits;
    }

    @Override
    public String toString() {
        return "TrafficResult{traffic=" + traffic.size() + " aircraft, advisories=" + advisories.size() + ", limits="
                + limits + "}";
    }
}
