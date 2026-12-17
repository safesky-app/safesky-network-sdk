package app.safesky.network;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One item of the traffic around you, immutable: an aircraft, or an advisory (an activity announced in an area,
 * told apart by a {@code transponderType} of {@code ADVISORY} and carrying its {@link #advisory()}; the client
 * keeps them in a list of their own). {@code id} is the identifier the SafeSky Network shows, never the sender's own
 * {@code id}. {@code distance} is in metres from the point you asked about ({@code null} for an area query).
 * Optional values are {@code null} when absent.
 */
public final class TrafficItem {

    private final String id;
    private final double latitude;
    private final double longitude;
    private final Integer altitude;
    private final Long lastUpdate;
    private final Double groundSpeed;
    private final Double course;
    private final String aircraftTypeName;
    private final Status status;
    private final Double verticalRate;
    private final String callSign;
    private final String transponderType;
    private final Long distance;
    private final Advisory advisory;

    TrafficItem(String id, double latitude, double longitude, Integer altitude, Long lastUpdate, Double groundSpeed,
                Double course, String aircraftTypeName, Status status, Double verticalRate, String callSign,
                String transponderType, Long distance) {
        this(id, latitude, longitude, altitude, lastUpdate, groundSpeed, course, aircraftTypeName, status, verticalRate,
                callSign, transponderType, distance, null);
    }

    TrafficItem(String id, double latitude, double longitude, Integer altitude, Long lastUpdate, Double groundSpeed,
                Double course, String aircraftTypeName, Status status, Double verticalRate, String callSign,
                String transponderType, Long distance, Advisory advisory) {
        this.id = id;
        this.latitude = latitude;
        this.longitude = longitude;
        this.altitude = altitude;
        this.lastUpdate = lastUpdate;
        this.groundSpeed = groundSpeed;
        this.course = course;
        this.aircraftTypeName = aircraftTypeName == null ? AircraftType.UNKNOWN.name() : aircraftTypeName;
        this.status = status == null ? Status.AIRBORNE : status;
        this.verticalRate = verticalRate;
        this.callSign = callSign;
        this.transponderType = transponderType;
        this.distance = distance;
        this.advisory = advisory;
    }

    static TrafficItem fromJson(Map<String, Object> d) {
        Object advisory = d.get("advisory");
        return new TrafficItem(Json.str(d, "id"), Json.dbl(d.get("latitude")), Json.dbl(d.get("longitude")),
                Json.integer(d.get("altitude")), Json.lng(d.get("last_update")), Json.dbl(d.get("ground_speed")),
                Json.dbl(d.get("course")), Json.str(d, "aircraft_type"),
                "GROUNDED".equals(d.get("status")) ? Status.GROUNDED : Status.AIRBORNE,
                Json.dbl(d.get("vertical_rate")), Json.str(d, "call_sign"), Json.str(d, "transponder_type"),
                Json.lng(d.get("distance")), advisory instanceof Map ? Advisory.fromJson(Json.map(advisory)) : null);
    }

    /**
     * Advisories apart (API specification 12.4): moves every item of {@code traffic} whose transponder type is
     * {@code ADVISORY} to the end of {@code advisories}, so an answer in the old shape (advisories among the
     * aircraft) and a UDP reply give the same two lists as the current HTTPS answer. Both lists must be mutable.
     */
    static void apart(List<TrafficItem> traffic, List<TrafficItem> advisories) {
        for (Iterator<TrafficItem> it = traffic.iterator(); it.hasNext();) {
            TrafficItem item = it.next();
            if (item.isAdvisory()) {
                advisories.add(item);
                it.remove();
            }
        }
    }

    public String id() {
        return id;
    }

    public double latitude() {
        return latitude;
    }

    public double longitude() {
        return longitude;
    }

    /** Whole metres above mean sea level, or {@code null}. */
    public Integer altitude() {
        return altitude;
    }

    /** Seconds since the epoch, UTC. */
    public Long lastUpdate() {
        return lastUpdate;
    }

    /** Metres per second, or {@code null}. */
    public Double groundSpeed() {
        return groundSpeed;
    }

    /** Degrees, true, or {@code null}. */
    public Double course() {
        return course;
    }

    /** The type, {@link AircraftType#UNKNOWN} for a type this version of the library does not know. */
    public AircraftType aircraftType() {
        return AircraftType.fromName(aircraftTypeName);
    }

    /** The type as the API named it, which may be newer than this version of the library. */
    public String aircraftTypeName() {
        return aircraftTypeName;
    }

    public Status status() {
        return status;
    }

    /** Metres per second, or {@code null}. */
    public Double verticalRate() {
        return verticalRate;
    }

    public String callSign() {
        return callSign;
    }

    /** For example {@code FLARM} or {@code ADS-B}, or {@code null}. */
    public String transponderType() {
        return transponderType;
    }

    /** Metres from the point you asked about, or {@code null} for an area query. */
    public Long distance() {
        return distance;
    }

    /** Whether this item is an advisory rather than an aircraft: {@code transponderType} is {@code ADVISORY}. */
    public boolean isAdvisory() {
        return "ADVISORY".equalsIgnoreCase(transponderType);
    }

    /**
     * The area of an advisory: over HTTPS its radius, remarks and outline; over UDP its radius only, when the reply
     * carries it ({@code null} otherwise). {@code null} for an aircraft.
     */
    public Advisory advisory() {
        return advisory;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TrafficItem)) {
            return false;
        }
        TrafficItem t = (TrafficItem) o;
        return Objects.equals(id, t.id) && Double.compare(latitude, t.latitude) == 0
                && Double.compare(longitude, t.longitude) == 0 && Objects.equals(altitude, t.altitude)
                && Objects.equals(lastUpdate, t.lastUpdate) && Objects.equals(groundSpeed, t.groundSpeed)
                && Objects.equals(course, t.course) && aircraftTypeName.equals(t.aircraftTypeName)
                && status == t.status && Objects.equals(verticalRate, t.verticalRate)
                && Objects.equals(callSign, t.callSign) && Objects.equals(transponderType, t.transponderType)
                && Objects.equals(distance, t.distance) && Objects.equals(advisory, t.advisory);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, latitude, longitude, altitude, lastUpdate, groundSpeed, course, aircraftTypeName,
                status, verticalRate, callSign, transponderType, distance, advisory);
    }

    @Override
    public String toString() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("latitude", latitude);
        m.put("longitude", longitude);
        m.put("altitude", altitude);
        m.put("last_update", lastUpdate);
        m.put("ground_speed", groundSpeed);
        m.put("course", course);
        m.put("aircraft_type", aircraftTypeName);
        m.put("status", status.name());
        m.put("vertical_rate", verticalRate);
        m.put("call_sign", callSign);
        m.put("transponder_type", transponderType);
        m.put("distance", distance);
        if (advisory != null) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("radius", advisory.radius());
            a.put("remarks", advisory.remarks());
            a.put("area", advisory.area());
            a.values().removeIf(Objects::isNull);
            m.put("advisory", a);
        }
        m.values().removeIf(Objects::isNull);
        return "TrafficItem" + Json.write(m);
    }
}
