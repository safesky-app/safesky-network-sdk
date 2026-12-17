package app.safesky.network;

/** The two UDP layouts (API specification 5.2). */
public enum UdpLayout {
    /** {@code SSN2}: the smallest datagram, about 80 bytes. The default. */
    BINARY,
    /** {@code SSN1}: a readable header line and a JSON array, for debugging. */
    TEXT
}
