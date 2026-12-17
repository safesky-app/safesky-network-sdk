package app.safesky.network;

/**
 * The addresses per kind of key (API specification 8.2 and 8.3). The prefix of the key picks one:
 * {@code ssn_test_} the sandbox, {@code ssn_live_} the live Network.
 */
public enum Environment {
    SANDBOX("ssn_test_", "https://sandbox-api.safesky-network.com", "sandbox-udp.safesky-network.com", 52100),
    PRODUCTION("ssn_live_", "https://api.safesky-network.com", "udp.safesky-network.com", 52100);

    private final String keyPrefix;
    private final String baseUrl;
    private final String udpHost;
    private final int udpPort;

    Environment(String keyPrefix, String baseUrl, String udpHost, int udpPort) {
        this.keyPrefix = keyPrefix;
        this.baseUrl = baseUrl;
        this.udpHost = udpHost;
        this.udpPort = udpPort;
    }

    public String keyPrefix() {
        return keyPrefix;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String udpHost() {
        return udpHost;
    }

    public int udpPort() {
        return udpPort;
    }

    /**
     * The environment of a key.
     *
     * @throws IllegalArgumentException when the key starts with neither {@code ssn_test_} nor {@code ssn_live_}
     */
    public static Environment forKey(String apiKey) {
        if (apiKey != null) {
            for (Environment e : values()) {
                if (apiKey.startsWith(e.keyPrefix)) {
                    return e;
                }
            }
        }
        throw new IllegalArgumentException("apiKey: a SafeSky Network API key starts with ssn_test_ or ssn_live_");
    }
}
