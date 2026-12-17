package app.safesky.network;

/** The state of the UDP link, as the client sees it from the replies of the API (API specification 4.8). */
public enum LinkState {
    /** No reply yet since the client started. */
    CONNECTING,
    /** The last send was answered. */
    CONNECTED,
    /** Sends went unanswered, under five seconds of silence since the last reply. */
    DEGRADED,
    /** Five seconds without a reply; the client rebinds the socket with a backoff. */
    LOST,
    /**
     * The API answered that the key is revoked or suspended: the link works, the key does not. Replace the key
     * in the SafeSky Network Developer Portal.
     */
    KEY_REVOKED
}
