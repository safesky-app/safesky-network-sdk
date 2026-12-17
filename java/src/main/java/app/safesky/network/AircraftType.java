package app.safesky.network;

/**
 * The aircraft types of the SafeSky Network API (API specification 4.4), in the order of their frozen UDP type
 * codes (specification 5.2): {@link #code()} never changes meaning.
 *
 * <p>A client may send every type except {@link #MILITARY}, {@link #STATIC_OBJECT} and {@link #SLACKLINE}, which
 * only appear in the traffic you receive. A drone sends its position with {@link #UAV} like any other aircraft.
 */
public enum AircraftType {
    UNKNOWN(true),
    GLIDER(true),
    PARA_GLIDER(true),
    HAND_GLIDER(true),
    HELICOPTER(true),
    UAV(true),
    PARACHUTE(true),
    MOTORPLANE(true),
    JET(true),
    AIRSHIP(true),
    BALLOON(true),
    GYROCOPTER(true),
    FLEX_WING_TRIKES(true),
    PARA_MOTOR(true),
    THREE_AXES_LIGHT_PLANE(true),
    PAV(true),
    MILITARY(false),
    STATIC_OBJECT(false),
    SLACKLINE(false);

    private static final AircraftType[] BY_CODE = values();

    private final boolean sendable;

    AircraftType(boolean sendable) {
        this.sendable = sendable;
    }

    /** The frozen type code of the UDP layouts. */
    public int code() {
        return ordinal();
    }

    /** Whether a client may send a position of this type. */
    public boolean isSendable() {
        return sendable;
    }

    /** The type of a UDP type code, {@link #UNKNOWN} for a code this version does not know. */
    public static AircraftType fromCode(int code) {
        return code >= 0 && code < BY_CODE.length ? BY_CODE[code] : UNKNOWN;
    }

    /** The type of a name as the API writes it, {@link #UNKNOWN} for a name this version does not know. */
    public static AircraftType fromName(String name) {
        if (name != null) {
            for (AircraftType t : BY_CODE) {
                if (t.name().equals(name)) {
                    return t;
                }
            }
        }
        return UNKNOWN;
    }
}
