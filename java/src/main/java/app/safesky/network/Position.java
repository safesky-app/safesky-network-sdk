package app.safesky.network;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One position of one aircraft, immutable, made with {@link #builder()}.
 *
 * <p>Units: degrees for {@code latitude}, {@code longitude} and {@code course} (true), metres above mean sea
 * level for {@code altitude}, metres per second for {@code groundSpeed} and {@code verticalRate}, metres for the
 * accuracies. {@code lastUpdate} is the time of the fix in seconds since the epoch (UTC); left empty, it is set
 * when the position is sent. {@code id} is your own stable identifier for the aircraft, at most 20 characters,
 * never personal data. {@code rfIds} lists at most 3 identifiers the aircraft also transmits (ICAO address,
 * FLARM ID, Remote ID).
 *
 * <p>Optional values are {@code null} when absent.
 */
public final class Position {

    private final String id;
    private final double latitude;
    private final double longitude;
    private final double altitude;
    private final double groundSpeed;
    private final double course;
    private final AircraftType aircraftType;
    private final Status status;
    private final Long lastUpdate;
    private final Double verticalRate;
    private final String callSign;
    private final List<String> rfIds;
    private final Double accuracy;
    private final Double altitudeAccuracy;

    private Position(Builder b) {
        this.id = b.id;
        this.latitude = b.latitude;
        this.longitude = b.longitude;
        this.altitude = b.altitude;
        this.groundSpeed = b.groundSpeed;
        this.course = b.course;
        this.aircraftType = b.aircraftType;
        this.status = b.status;
        this.lastUpdate = b.lastUpdate;
        this.verticalRate = b.verticalRate;
        this.callSign = b.callSign;
        this.rfIds = b.rfIds == null ? null : Collections.unmodifiableList(new ArrayList<>(b.rfIds));
        this.accuracy = b.accuracy;
        this.altitudeAccuracy = b.altitudeAccuracy;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A builder holding the values of this position, to make a changed copy. */
    public Builder toBuilder() {
        Builder b = new Builder();
        b.id = id;
        b.latitude = latitude;
        b.longitude = longitude;
        b.altitude = altitude;
        b.groundSpeed = groundSpeed;
        b.course = course;
        b.aircraftType = aircraftType;
        b.status = status;
        b.lastUpdate = lastUpdate;
        b.verticalRate = verticalRate;
        b.callSign = callSign;
        b.rfIds = rfIds;
        b.accuracy = accuracy;
        b.altitudeAccuracy = altitudeAccuracy;
        b.set = Builder.ALL_REQUIRED;
        return b;
    }

    /** This position with {@code lastUpdate} set to now (whole seconds) when it was left empty. */
    public Position stamped() {
        if (lastUpdate != null) {
            return this;
        }
        return toBuilder().lastUpdate(System.currentTimeMillis() / 1000).build();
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

    /** Metres above mean sea level. */
    public double altitude() {
        return altitude;
    }

    /** Metres per second. */
    public double groundSpeed() {
        return groundSpeed;
    }

    /** Degrees, true. */
    public double course() {
        return course;
    }

    public AircraftType aircraftType() {
        return aircraftType;
    }

    public Status status() {
        return status;
    }

    /** Seconds since the epoch, UTC, or {@code null} to be set when the position is sent. */
    public Long lastUpdate() {
        return lastUpdate;
    }

    /** Metres per second, or {@code null}. */
    public Double verticalRate() {
        return verticalRate;
    }

    public String callSign() {
        return callSign;
    }

    /** At most 3 identifiers the aircraft also transmits, or {@code null}. */
    public List<String> rfIds() {
        return rfIds;
    }

    /** Metres, or {@code null}. */
    public Double accuracy() {
        return accuracy;
    }

    /** Metres, or {@code null}. */
    public Double altitudeAccuracy() {
        return altitudeAccuracy;
    }

    /**
     * Checks what the library can check before sending. The API checks everything again.
     *
     * @throws IllegalArgumentException naming the field that is wrong
     */
    public void validate() {
        if (id == null || id.isEmpty() || id.length() > 20 || !id.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new IllegalArgumentException("id: 1 to 20 printable ASCII characters without spaces");
        }
        if (!(latitude >= -90 && latitude <= 90) || !(longitude >= -180 && longitude <= 180)) {
            throw new IllegalArgumentException("latitude or longitude out of range");
        }
        if (aircraftType == null || !aircraftType.isSendable()) {
            StringBuilder names = new StringBuilder();
            for (AircraftType t : AircraftType.values()) {
                if (t.isSendable()) {
                    names.append(names.length() == 0 ? "" : ", ").append(t.name());
                }
            }
            throw new IllegalArgumentException("aircraftType: one of " + names);
        }
        if (status == null) {
            throw new IllegalArgumentException("status: AIRBORNE or GROUNDED");
        }
        if (rfIds != null && rfIds.size() > 3) {
            throw new IllegalArgumentException("rfIds: at most 3");
        }
        if (callSign != null && !callSign.chars().allMatch(c -> c < 0x80)) {
            throw new IllegalArgumentException("callSign: ASCII characters only");
        }
    }

    /** The JSON object of the HTTPS API, fields in the documented order. */
    Map<String, Object> toJson() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("latitude", latitude);
        out.put("longitude", longitude);
        out.put("altitude", altitude);
        out.put("last_update", lastUpdate);
        out.put("ground_speed", groundSpeed);
        out.put("course", course);
        out.put("aircraft_type", aircraftType.name());
        out.put("status", status.name());
        if (verticalRate != null) {
            out.put("vertical_rate", verticalRate);
        }
        if (callSign != null) {
            out.put("call_sign", callSign);
        }
        if (rfIds != null) {
            out.put("rf_ids", rfIds);
        }
        if (accuracy != null) {
            out.put("accuracy", accuracy);
        }
        if (altitudeAccuracy != null) {
            out.put("altitude_accuracy", altitudeAccuracy);
        }
        return out;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Position)) {
            return false;
        }
        Position p = (Position) o;
        return id.equals(p.id) && Double.compare(latitude, p.latitude) == 0
                && Double.compare(longitude, p.longitude) == 0 && Double.compare(altitude, p.altitude) == 0
                && Double.compare(groundSpeed, p.groundSpeed) == 0 && Double.compare(course, p.course) == 0
                && aircraftType == p.aircraftType && status == p.status && Objects.equals(lastUpdate, p.lastUpdate)
                && Objects.equals(verticalRate, p.verticalRate) && Objects.equals(callSign, p.callSign)
                && Objects.equals(rfIds, p.rfIds) && Objects.equals(accuracy, p.accuracy)
                && Objects.equals(altitudeAccuracy, p.altitudeAccuracy);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, latitude, longitude, altitude, groundSpeed, course, aircraftType, status, lastUpdate,
                verticalRate, callSign, rfIds, accuracy, altitudeAccuracy);
    }

    @Override
    public String toString() {
        return "Position" + Json.write(toJson());
    }

    /**
     * Makes a {@link Position}. {@code id}, {@code latitude}, {@code longitude}, {@code altitude},
     * {@code groundSpeed}, {@code course} and {@code aircraftType} are required; {@code status} is
     * {@link Status#AIRBORNE} unless set.
     */
    public static final class Builder {
        private static final int ID = 1, LAT = 2, LNG = 4, ALT = 8, GS = 16, COURSE = 32, TYPE = 64;
        private static final int ALL_REQUIRED = ID | LAT | LNG | ALT | GS | COURSE | TYPE;

        private int set;
        private String id;
        private double latitude;
        private double longitude;
        private double altitude;
        private double groundSpeed;
        private double course;
        private AircraftType aircraftType;
        private Status status = Status.AIRBORNE;
        private Long lastUpdate;
        private Double verticalRate;
        private String callSign;
        private List<String> rfIds;
        private Double accuracy;
        private Double altitudeAccuracy;

        private Builder() {
        }

        /** Your own stable identifier for the aircraft, at most 20 characters, never a name or an email. */
        public Builder id(String id) {
            this.id = id;
            set |= ID;
            return this;
        }

        /** Decimal degrees, WGS 84. */
        public Builder latitude(double latitude) {
            this.latitude = latitude;
            set |= LAT;
            return this;
        }

        /** Decimal degrees, WGS 84. */
        public Builder longitude(double longitude) {
            this.longitude = longitude;
            set |= LNG;
            return this;
        }

        /** Metres above mean sea level (not above the ellipsoid, not feet). */
        public Builder altitude(double altitude) {
            this.altitude = altitude;
            set |= ALT;
            return this;
        }

        /** Metres per second. */
        public Builder groundSpeed(double groundSpeed) {
            this.groundSpeed = groundSpeed;
            set |= GS;
            return this;
        }

        /** Degrees, true. */
        public Builder course(double course) {
            this.course = course;
            set |= COURSE;
            return this;
        }

        public Builder aircraftType(AircraftType aircraftType) {
            this.aircraftType = aircraftType;
            set |= TYPE;
            return this;
        }

        public Builder status(Status status) {
            this.status = status;
            return this;
        }

        /** Time of the fix, seconds since the epoch, UTC. {@code null} (the default) means now. */
        public Builder lastUpdate(Long lastUpdate) {
            this.lastUpdate = lastUpdate;
            return this;
        }

        /** Metres per second, or {@code null}. */
        public Builder verticalRate(Double verticalRate) {
            this.verticalRate = verticalRate;
            return this;
        }

        /** Text shown to others, ASCII. */
        public Builder callSign(String callSign) {
            this.callSign = callSign;
            return this;
        }

        /** At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID). */
        public Builder rfIds(List<String> rfIds) {
            this.rfIds = rfIds;
            return this;
        }

        /** At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID). */
        public Builder rfIds(String... rfIds) {
            this.rfIds = rfIds == null ? null : Arrays.asList(rfIds);
            return this;
        }

        /** Metres, or {@code null}. */
        public Builder accuracy(Double accuracy) {
            this.accuracy = accuracy;
            return this;
        }

        /** Metres, or {@code null}. */
        public Builder altitudeAccuracy(Double altitudeAccuracy) {
            this.altitudeAccuracy = altitudeAccuracy;
            return this;
        }

        /**
         * The position, validated.
         *
         * @throws IllegalArgumentException when a required value is missing or a value is wrong
         */
        public Position build() {
            if ((set & ALL_REQUIRED) != ALL_REQUIRED) {
                List<String> missing = new ArrayList<>();
                String[] names = {"id", "latitude", "longitude", "altitude", "groundSpeed", "course", "aircraftType"};
                for (int i = 0; i < names.length; i++) {
                    if ((set & (1 << i)) == 0) {
                        missing.add(names[i]);
                    }
                }
                throw new IllegalArgumentException("missing: " + String.join(", ", missing));
            }
            Position p = new Position(this);
            p.validate();
            return p;
        }
    }
}
