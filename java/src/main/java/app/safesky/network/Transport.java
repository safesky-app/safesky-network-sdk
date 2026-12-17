package app.safesky.network;

/** How {@link SafeSkyNetworkClient#sendPosition(Position)} reaches the API. */
public enum Transport {
    /** One datagram out, the traffic in the reply. For devices in the air, on mobile networks. The default. */
    UDP,
    /** A signed HTTPS request. For servers. */
    HTTPS
}
