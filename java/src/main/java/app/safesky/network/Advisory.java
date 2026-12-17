package app.safesky.network;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What an advisory announces (API specification 4.9): an activity in an area, most often a drone operation, rather
 * than an aircraft in flight. Immutable; carried by {@link TrafficItem#advisory()} on the items of
 * {@link SendResult#advisories()} and {@link TrafficResult#advisories()}. Over HTTPS it carries the radius, the
 * remarks and the outline; over UDP, the radius only, when the reply carries it (never the remarks or the outline).
 */
public final class Advisory {

    private final Integer radius;
    private final String remarks;
    private final Map<String, Object> area;

    Advisory(Integer radius, String remarks, Map<String, Object> area) {
        this.radius = radius;
        this.remarks = remarks;
        this.area = area == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(area));
    }

    static Advisory fromJson(Map<String, Object> d) {
        Object area = d.get("area");
        return new Advisory(Json.integer(d.get("radius")), Json.str(d, "remarks"),
                area instanceof Map ? Json.map(area) : null);
    }

    /**
     * Metres from the centre. A circle of this radius always holds the whole area, so it is the safe side when
     * you draw a circle only. {@code null} only when the API left it out.
     */
    public Integer radius() {
        return radius;
    }

    /** Free text from the operator, for display, or {@code null}. */
    public String remarks() {
        return remarks;
    }

    /**
     * The outline as the API wrote it, a GeoJSON geometry object ({@code type} and {@code coordinates}, a
     * {@code Polygon} or a {@code MultiPolygon}) read as nested lists and maps, numbers as {@code Long} or
     * {@code Double}. {@code null} for an area around a point.
     */
    public Map<String, Object> area() {
        return area;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Advisory)) {
            return false;
        }
        Advisory a = (Advisory) o;
        return Objects.equals(radius, a.radius) && Objects.equals(remarks, a.remarks) && Objects.equals(area, a.area);
    }

    @Override
    public int hashCode() {
        return Objects.hash(radius, remarks, area);
    }

    @Override
    public String toString() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("radius", radius);
        m.put("remarks", remarks);
        m.put("area", area);
        m.values().removeIf(Objects::isNull);
        return "Advisory" + Json.write(m);
    }
}
