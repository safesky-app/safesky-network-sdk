package app.safesky.network;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.LongSupplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLHandshakeException;

/**
 * The SafeSky Network API client (API specification 4.7 and 4.8), for one API key.
 *
 * <p>Two calls cover most integrations: {@link #sendPosition(Position)} sends the position of one aircraft and
 * returns the traffic around it, over UDP (binary by default) or HTTPS; {@link #getTraffic(double, double)}
 * returns the traffic around a point, over HTTPS.
 *
 * <p>Signing, retries, waiting when the API asks for it, putting together UDP replies cut into several datagrams,
 * the one second cadence per aircraft and the supervision of the UDP link in flight are handled here, so an
 * integration built on this client behaves as the technical check of the SafeSky Network Developer Portal expects and
 * keeps working on an unstable cellular link.
 *
 * <pre>{@code
 * try (SafeSkyNetworkClient client = SafeSkyNetworkClient.builder("ssn_test_...").build()) {
 *     SendResult result = client.sendPosition(Position.builder()
 *             .id("my-aircraft-1").latitude(50.6943).longitude(4.3907).altitude(450)
 *             .groundSpeed(42).course(270).aircraftType(AircraftType.MOTORPLANE).build());
 *     for (TrafficItem aircraft : result.traffic()) {
 *         System.out.println(aircraft.id() + " " + aircraft.distance());
 *     }
 * }
 * }</pre>
 *
 * <p>A client is safe to use from several threads: UDP sends are serialised, one at a time, and a newer position
 * of an aircraft replaces one still waiting.
 */
public final class SafeSkyNetworkClient implements AutoCloseable {

    /** The version of this library. */
    public static final String VERSION = "0.3.0";

    static final String USER_AGENT = "safesky-network-java/" + VERSION;
    static final int MAX_BATCH = 500;
    /** The most ids one traffic query may leave out (API: {@code GET /v1/traffic}, {@code id}). */
    public static final int MAX_TRAFFIC_IDS = 50;
    static final int GZIP_ABOVE_BYTES = 1024;

    private static final System.Logger LOG = System.getLogger("app.safesky.network");
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final String apiKey;
    private final String kid;
    private final byte[] kidBytes;
    private final byte[] httpKey;
    private final byte[] udpKey;
    private final String baseUrl;
    private final String hostHeader;
    private final String udpHost;
    private final int udpPort;
    private final Transport transport;
    private final UdpLayout udpLayout;
    private final Duration timeout;
    private final Duration udpReplyTimeout;
    private final int maxRetries;
    private final Duration minInterval;
    private final LinkSupervisionOptions linkSupervision;
    private final HttpClient http;

    private final Map<String, Sent> lastSent = new ConcurrentHashMap<>();
    private final Object udpLock = new Object();
    private UdpTransport udp;
    private volatile boolean closed;

    private final LinkSupervisor link;
    private volatile LinkObserver observer = new LinkObserver() { };
    private final Map<String, Long> waiting = new HashMap<>();
    private long tickets;

    // Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
    private volatile LongSupplier clock = System::nanoTime;
    private volatile BiFunction<String, Integer, UdpTransport> transportFactory = DatagramTransport::new;
    private volatile DoubleUnaryOperator jitter =
            upTo -> upTo > 0 ? ThreadLocalRandom.current().nextDouble() * upTo : 0;

    private static final class Sent {
        final long at;
        final long lastUpdate;
        final List<TrafficItem> traffic;
        final List<TrafficItem> advisories;

        Sent(long at, long lastUpdate, List<TrafficItem> traffic, List<TrafficItem> advisories) {
            this.at = at;
            this.lastUpdate = lastUpdate;
            this.traffic = traffic;
            this.advisories = advisories;
        }
    }

    private SafeSkyNetworkClient(Builder b) {
        Environment environment = Environment.forKey(b.apiKey);
        this.apiKey = b.apiKey;
        this.kid = Signing.deriveKid(apiKey);
        this.kidBytes = Signing.kidBytes(apiKey);
        this.httpKey = Signing.deriveKey(apiKey, Signing.INFO_HTTP);
        this.udpKey = Signing.deriveKey(apiKey, Signing.INFO_UDP);
        String url = b.baseUrl != null ? b.baseUrl : environment.baseUrl();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        this.baseUrl = url;
        this.hostHeader = hostHeader(URI.create(url));
        this.udpHost = b.udpHost != null ? b.udpHost : environment.udpHost();
        this.udpPort = b.udpHost != null ? b.udpPort : environment.udpPort();
        this.transport = b.transport;
        this.udpLayout = b.udpLayout;
        this.timeout = b.timeout;
        this.udpReplyTimeout = b.udpReplyTimeout;
        this.maxRetries = b.maxRetries;
        this.minInterval = b.minInterval;
        this.linkSupervision = b.linkSupervision;
        this.link = new LinkSupervisor(linkSupervision);
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build();
    }

    /**
     * A builder for a client of this key: {@code ssn_test_} reaches the sandbox, {@code ssn_live_} the live
     * Network. The key is checked by {@link Builder#build()}.
     */
    public static Builder builder(String apiKey) {
        return new Builder(apiKey);
    }

    // ------------------------------------------------------------ public calls

    /** Sends one position with the client's transport and returns the traffic around it. */
    public SendResult sendPosition(Position position) {
        return sendPosition(position, null, null, null);
    }

    /** Sends one position over the given transport ({@code null} for the client's) and returns the traffic. */
    public SendResult sendPosition(Position position, Transport transport) {
        return sendPosition(position, transport, null, null);
    }

    /**
     * Sends one position and returns the traffic around it.
     *
     * <p>Over UDP, no answer is not an error: {@link SendResult#accepted()} is then {@code null},
     * {@link SendResult#link()} says how the link is doing, and the next position simply follows. A refusal
     * raises {@link RefusedException} on both transports. {@code radius} and {@code altitudeDelta} (metres,
     * {@code null} for the API's defaults) tune the traffic returned over HTTPS.
     *
     * @param transport {@code null} for the client's transport
     * @throws IllegalArgumentException when the position is not valid; nothing is sent
     * @throws RefusedException when the API refused the position
     * @throws RateLimitedException when the API still answered 429 after the retries (HTTPS)
     * @throws TransportException when the API could not be reached (HTTPS after the retries), or the UDP socket
     *                            failed for a reason that is not a network condition
     */
    public SendResult sendPosition(Position position, Transport transport, Integer radius, Integer altitudeDelta) {
        ensureOpen();
        Objects.requireNonNull(position, "position");
        Position p = position.stamped();
        p.validate();
        Transport t = transport != null ? transport : this.transport;
        Sent skipped = skip(p);
        if (skipped != null) {
            return new SendResult(null, skipped.traffic, skipped.advisories, t, true,
                    t == Transport.UDP ? linkStatus() : null);
        }
        SendResult result;
        if (t == Transport.UDP) {
            result = sendUdp(p);
        } else {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("radius", radius);
            params.put("altitude_delta", altitudeDelta);
            Map<String, Object> answer = request("POST", "/v1/positions", query(params), p.toJson());
            List<TrafficItem> traffic = items(answer.get("traffic"));
            List<TrafficItem> advisories = items(answer.get("advisories"));
            TrafficItem.apart(traffic, advisories);
            result = new SendResult(Boolean.TRUE.equals(answer.get("accepted")), traffic, advisories, Transport.HTTPS,
                    false, null);
        }
        if (!result.skipped()) {
            lastSent.put(p.id(), new Sent(clock.getAsLong(), p.lastUpdate(), result.traffic(), result.advisories()));
        }
        return result;
    }

    /**
     * Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500 (gzipped
     * when large). One refused position never fails the others: it is listed in {@link BatchResult#refused()}
     * with its index in this list.
     *
     * @throws IllegalArgumentException when a position is not valid; nothing is sent
     */
    public BatchResult sendPositions(List<Position> positions) {
        ensureOpen();
        List<Position> stamped = new ArrayList<>(positions.size());
        for (Position p : positions) {
            Position s = Objects.requireNonNull(p, "position").stamped();
            s.validate();
            stamped.add(s);
        }
        int accepted = 0;
        List<RefusedPosition> refused = new ArrayList<>();
        for (int start = 0; start < stamped.size(); start += MAX_BATCH) {
            List<Map<String, Object>> chunk = new ArrayList<>();
            for (Position p : stamped.subList(start, Math.min(stamped.size(), start + MAX_BATCH))) {
                chunk.add(p.toJson());
            }
            Map<String, Object> answer = request("POST", "/v1/positions", "", chunk);
            Integer count = Json.integer(answer.get("accepted_count"));
            accepted += count == null ? 0 : count;
            for (Object o : Json.list(answer.get("refused"))) {
                Map<String, Object> r = Json.map(o);
                Integer index = Json.integer(r.get("index"));
                refused.add(new RefusedPosition(start + (index == null ? 0 : index), Json.str(r, "id"),
                        Json.str(r, "reason"), Json.str(r, "field"), Json.str(r, "message")));
            }
        }
        return new BatchResult(accepted, refused);
    }

    /** The traffic around a point, within the API's default radius. */
    public TrafficResult getTraffic(double latitude, double longitude) {
        return getTraffic(latitude, longitude, null, null, null);
    }

    /** The traffic around a point, {@code radius} in metres ({@code null} for the API's default). */
    public TrafficResult getTraffic(double latitude, double longitude, Integer radius) {
        return getTraffic(latitude, longitude, radius, null, null);
    }

    /**
     * The traffic around a point. {@code radius} in metres (the API applies its default and maximum),
     * {@code altitudeMin} and {@code altitudeMax} in metres above mean sea level; {@code null} leaves one out.
     */
    public TrafficResult getTraffic(double latitude, double longitude, Integer radius, Integer altitudeMin,
                                    Integer altitudeMax) {
        return getTraffic(latitude, longitude, radius, altitudeMin, altitudeMax, null);
    }

    /**
     * The traffic around a point. {@code radius} in metres (the API applies its default and maximum),
     * {@code altitudeMin} and {@code altitudeMax} in metres above mean sea level; {@code null} leaves one out.
     * {@code ids} are the ids you publish your own aircraft under (one for an app, several for a batch,
     * {@link #MAX_TRAFFIC_IDS} at most): they stay out of the answer, as in the reply to a position, even while
     * you are not publishing. {@code null} or an empty list leaves them out.
     *
     * @throws IllegalArgumentException when {@code ids} holds more than {@link #MAX_TRAFFIC_IDS} ids or an id
     *                                  that is not 1 to 20 printable ASCII characters without spaces or commas;
     *                                  nothing is sent
     */
    public TrafficResult getTraffic(double latitude, double longitude, Integer radius, Integer altitudeMin,
                                    Integer altitudeMax, List<String> ids) {
        ensureOpen();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("lat", Json.number(latitude));
        params.put("lng", Json.number(longitude));
        params.put("radius", radius);
        params.put("altitude_min", altitudeMin);
        params.put("altitude_max", altitudeMax);
        params.put("id", ids(ids));
        return traffic(query(params));
    }

    /** The traffic in a bounding box (of any size). */
    public TrafficResult getTrafficInBox(double minLatitude, double minLongitude, double maxLatitude,
                                         double maxLongitude) {
        return getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, null, null, null);
    }

    /**
     * The traffic in a bounding box (of any size), {@code altitudeMin} and {@code altitudeMax}
     * in metres above mean sea level ({@code null} leaves one out).
     */
    public TrafficResult getTrafficInBox(double minLatitude, double minLongitude, double maxLatitude,
                                         double maxLongitude, Integer altitudeMin, Integer altitudeMax) {
        return getTrafficInBox(minLatitude, minLongitude, maxLatitude, maxLongitude, altitudeMin, altitudeMax, null);
    }

    /**
     * The traffic in a bounding box (of any size), {@code altitudeMin} and {@code altitudeMax}
     * in metres above mean sea level ({@code null} leaves one out); {@code ids} as in
     * {@link #getTraffic(double, double, Integer, Integer, Integer, List)}.
     *
     * @throws IllegalArgumentException when {@code ids} is not valid; nothing is sent
     */
    public TrafficResult getTrafficInBox(double minLatitude, double minLongitude, double maxLatitude,
                                         double maxLongitude, Integer altitudeMin, Integer altitudeMax,
                                         List<String> ids) {
        ensureOpen();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("bbox", Json.number(minLongitude) + "," + Json.number(minLatitude) + ","
                + Json.number(maxLongitude) + "," + Json.number(maxLatitude));
        params.put("altitude_min", altitudeMin);
        params.put("altitude_max", altitudeMax);
        params.put("id", ids(ids));
        return traffic(query(params));
    }

    /** The {@code id} query value: your own aircraft's ids joined with commas, or {@code null} when there are none. */
    static String ids(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        if (ids.size() > MAX_TRAFFIC_IDS) {
            throw new IllegalArgumentException("ids: at most " + MAX_TRAFFIC_IDS + " ids in one traffic query");
        }
        for (String one : ids) {
            if (one == null || one.isEmpty() || one.length() > 20
                    || !one.chars().allMatch(c -> c > 0x20 && c < 0x7f && c != ',')) {
                throw new IllegalArgumentException(
                        "ids: each id is 1 to 20 printable ASCII characters without spaces or commas");
            }
        }
        return String.join(",", ids);
    }

    /**
     * The API's public health answer, for example {@code {ok=true, backend=sandbox, udp_port=52100}}. Needs no
     * signature.
     *
     * @throws TransportException when the API could not be reached or did not answer 200
     */
    public Map<String, Object> health() {
        ensureOpen();
        String what = "GET /v1/network/health";
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/network/health"))
                .timeout(timeout)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<byte[]> res;
        try {
            res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw transportError(what, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException(what + ": interrupted", e);
        }
        if (res.statusCode() / 100 != 2) {
            throw new TransportException(what + ": HTTP " + res.statusCode());
        }
        return answerJson(res, false);
    }

    /** Closes the UDP socket. The client cannot be used afterwards. */
    @Override
    public void close() {
        closed = true;
        synchronized (udpLock) {
            if (udp != null) {
                udp.close();
                udp = null;
            }
        }
        // HttpClient is AutoCloseable from Java 21; on older versions its resources go with the client.
        Object client = http;
        if (client instanceof AutoCloseable) {
            try {
                ((AutoCloseable) client).close();
            } catch (Exception ignored) {
                // nothing more to release
            }
        }
    }

    // ------------------------------------------------------------ the link

    /** The UDP link as the client sees it from the replies of the API (specification 4.8). */
    public LinkStatus linkStatus() {
        return link.status(clock.getAsLong());
    }

    /**
     * Registers what the app wants to hear: every change of {@link LinkState}, and the rate limited offline
     * warnings. Replaces the previous observer.
     */
    public void setLinkObserver(LinkObserver observer) {
        this.observer = Objects.requireNonNull(observer, "observer");
    }

    /**
     * Tells the client that the network changed (a new interface, a new address): the next send rebinds the
     * socket first, whatever the backoff. Ignored during the startup grace. Every call counts: when the platform
     * tells you which network it reported, prefer {@link #notifyNetworkChanged(String)}.
     */
    public void notifyNetworkChanged() {
        notifyNetworkChanged(null);
    }

    /**
     * Tells the client that the network changed, naming the network the platform reported: {@code networkId} is a
     * value that identifies it (on Android, for example, the handle of the {@code Network} and its transport, such
     * as {@code "100:cellular"}). The same network reported again is ignored, so a platform callback that fires at
     * every change of capabilities does not rebind a working socket. A new identity is recorded even during the
     * startup grace, then the call is taken into account as {@link #notifyNetworkChanged()}. {@code null} counts
     * every call, as {@link #notifyNetworkChanged()}.
     */
    public void notifyNetworkChanged(String networkId) {
        link.noteNetworkChanged(clock.getAsLong(), networkId);
    }

    /** The shared link scenarios inject the clock, the transport and the jitter here. Tests only. */
    void useTestHooks(LongSupplier clock, BiFunction<String, Integer, UdpTransport> transportFactory,
                      DoubleUnaryOperator jitter) {
        this.clock = clock;
        this.transportFactory = transportFactory;
        this.jitter = jitter;
    }

    // ------------------------------------------------------------ accessors

    /** The key identifier derived from the key. The key itself never travels. */
    public String kid() {
        return kid;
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

    public Transport transport() {
        return transport;
    }

    public UdpLayout udpLayout() {
        return udpLayout;
    }

    public Duration timeout() {
        return timeout;
    }

    public Duration udpReplyTimeout() {
        return udpReplyTimeout;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public Duration minInterval() {
        return minInterval;
    }

    /** The parameters of link supervision (specification 4.8). */
    public LinkSupervisionOptions linkSupervision() {
        return linkSupervision;
    }

    // ------------------------------------------------------------ cadence

    /**
     * The last send (its traffic and advisories) when this position must not be sent: same aircraft less than
     * {@code minInterval} ago, or a fix that is not newer than the last one sent (the API would drop both).
     * {@code null} to send it.
     */
    private Sent skip(Position p) {
        Sent last = lastSent.get(p.id());
        if (last == null) {
            return null;
        }
        if (clock.getAsLong() - last.at < minInterval.toNanos() || p.lastUpdate() <= last.lastUpdate) {
            LOG.log(System.Logger.Level.DEBUG, "position of {0} not sent: less than {1} after the previous one",
                    p.id(), minInterval);
            return last;
        }
        return null;
    }

    // ------------------------------------------------------------ HTTPS

    private TrafficResult traffic(String query) {
        Map<String, Object> answer = request("GET", "/v1/traffic", query, null);
        List<TrafficItem> traffic = items(answer.get("traffic"));
        List<TrafficItem> advisories = items(answer.get("advisories"));
        TrafficItem.apart(traffic, advisories);
        return new TrafficResult(traffic, advisories, new LinkedHashMap<>(Json.map(answer.get("limits"))));
    }

    private static List<TrafficItem> items(Object list) {
        List<TrafficItem> out = new ArrayList<>();
        for (Object o : Json.list(list)) {
            out.add(TrafficItem.fromJson(Json.map(o)));
        }
        return out;
    }

    private Map<String, Object> request(String method, String path, String query, Object body) {
        byte[] raw = body == null ? new byte[0] : Json.write(body).getBytes(StandardCharsets.UTF_8);
        boolean gzipped = raw.length > GZIP_ABOVE_BYTES;
        if (gzipped) {
            raw = gzip(raw);
        }
        URI uri = URI.create(baseUrl + path + (query.isEmpty() ? "" : "?" + query));
        String what = method + " " + path;
        for (int attempt = 0; ; attempt++) {
            // A new date and nonce for every attempt: a nonce is accepted once.
            String date = DATE.format(Instant.now().truncatedTo(ChronoUnit.MILLIS));
            String nonce = UUID.randomUUID().toString();
            String canonical = Signing.canonicalRequest(method, path, query, hostHeader, date, nonce, raw);
            HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                    .timeout(timeout)
                    .header("Authorization", Signing.authorizationHeader(kid, Signing.signHttp(httpKey, canonical)))
                    .header("X-SS-Date", date)
                    .header("X-SS-Nonce", nonce)
                    .header("X-SS-Alg", Signing.ALGORITHM)
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "gzip")
                    .header("User-Agent", USER_AGENT);
            if (body != null) {
                rb.header("Content-Type", "application/json");
            }
            if (gzipped) {
                rb.header("Content-Encoding", "gzip");
            }
            if (method.equals("POST")) {
                rb.POST(HttpRequest.BodyPublishers.ofByteArray(raw));
            } else {
                rb.GET();
            }
            HttpResponse<byte[]> res;
            try {
                res = http.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            } catch (IOException e) {
                if (isCertificateError(e) || attempt >= maxRetries) {
                    throw transportError(what, e); // retrying will not fix a certificate
                }
                sleep(backoff(attempt));
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TransportException(what + ": interrupted", e);
            }
            int status = res.statusCode();
            if (status / 100 == 2) {
                return answerJson(res, false);
            }
            Map<String, Object> answer = answerJson(res, true);
            String reason = Json.str(answer, "reason");
            String message = Json.str(answer, "message");
            Refusal refusal = new Refusal(status, reason != null ? reason : "http_" + status, Json.str(answer, "field"),
                    message != null ? message : "HTTP " + status);
            if (status == 429) {
                Double retryAfter = retryAfter(res.headers().firstValue("Retry-After").orElse(null));
                if (attempt >= maxRetries) {
                    throw new RateLimitedException(refusal, retryAfter);
                }
                double wait = retryAfter != null ? retryAfter : backoff(attempt);
                LOG.log(System.Logger.Level.INFO, "rate limited ({0}), waiting {1}s as asked", refusal.reason(), wait);
                sleep(wait);
            } else if (status == 502 || status == 503 || status == 504) {
                // The API or its front door is unavailable: the message itself is not at fault.
                if (attempt >= maxRetries) {
                    throw new TransportException(what + ": " + status + " after " + (attempt + 1) + " attempts");
                }
                sleep(backoff(attempt));
            } else {
                // Other refusals are final: retrying the same message would be refused again.
                throw new RefusedException(refusal);
            }
        }
    }

    private static Map<String, Object> answerJson(HttpResponse<byte[]> res, boolean tolerate) {
        byte[] data = res.body() == null ? new byte[0] : res.body();
        try {
            String encoding = res.headers().firstValue("Content-Encoding").orElse("");
            if (encoding.toLowerCase(Locale.ROOT).contains("gzip")) {
                data = gunzip(data);
            }
            if (data.length == 0) {
                return Collections.emptyMap();
            }
            return Json.map(Json.read(new String(data, StandardCharsets.UTF_8)));
        } catch (RuntimeException e) {
            if (tolerate) {
                return Collections.emptyMap();
            }
            throw new SafeSkyNetworkException("the API answered " + res.statusCode() + " with a body that is not JSON",
                    e);
        }
    }

    private static Double retryAfter(String value) {
        if (value == null) {
            return null;
        }
        try {
            double seconds = Double.parseDouble(value.trim());
            return Double.isNaN(seconds) ? null : Math.min(Math.max(seconds, 0.0), 300.0);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 1, 2, 4 seconds and so on, with jitter so that many devices do not retry together. */
    static double backoff(int attempt) {
        return Math.min(Math.pow(2, attempt), 30) * (0.5 + ThreadLocalRandom.current().nextDouble() / 2);
    }

    private static void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransportException("interrupted while waiting to retry", e);
        }
    }

    private static boolean isCertificateError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof CertificateException || t instanceof CertPathValidatorException) {
                return true;
            }
            if (t instanceof SSLHandshakeException && t.getMessage() != null
                    && (t.getMessage().contains("PKIX") || t.getMessage().contains("certificate"))) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static TransportException transportError(String what, IOException e) {
        if (isCertificateError(e)) {
            return new TransportException(what + ": the certificate of the API could not be verified (" + e.getMessage()
                    + "). This Java does not trust the issuer of the certificate: use a current JDK, check the trust "
                    + "store given with -Djavax.net.ssl.trustStore, and when a proxy or an antivirus inspects HTTPS, "
                    + "import its certificate into the trust store with keytool.", e);
        }
        String detail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        return new TransportException(what + ": " + detail, e);
    }

    private static String hostHeader(URI uri) {
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("baseUrl: an absolute URL such as https://api.example.com");
        }
        int port = uri.getPort();
        boolean secure = "https".equalsIgnoreCase(uri.getScheme());
        boolean defaultPort = port == -1 || (secure && port == 443) || (!secure && port == 80);
        return defaultPort ? uri.getHost() : uri.getHost() + ":" + port;
    }

    /** The query as sent and signed: parameters in the given order, {@code null} values left out. */
    static String query(Map<String, Object> params) {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, Object> e : params.entrySet()) {
            if (e.getValue() == null) {
                continue;
            }
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(e.getKey()).append('=').append(encode(String.valueOf(e.getValue())));
        }
        return out.toString();
    }

    private static String encode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.'
                    || c == '_' || c == '~' || c == ',') {
                out.append((char) c);
            } else {
                out.append('%').append(String.format("%02X", c));
            }
        }
        return out.toString();
    }

    private static byte[] gzip(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static byte[] gunzip(byte[] data) {
        try (GZIPInputStream z = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return z.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ------------------------------------------------------------ UDP

    /**
     * One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
     * aircraft replaces it (the older returns {@code skipped}), so positions never pile up behind a slow link.
     */
    private SendResult sendUdp(Position p) {
        byte[] datagram;
        if (udpLayout == UdpLayout.BINARY) {
            byte[] payload = Codec.binaryPayload(p);
            datagram = Codec.binaryDatagram(kidBytes, Signing.signUdp(udpKey, payload), payload);
        } else {
            byte[] payload = Codec.textPayload(p);
            datagram = Codec.textDatagram(kid, Signing.signUdp(udpKey, payload), payload);
        }
        long ticket;
        synchronized (waiting) {
            ticket = ++tickets;
            waiting.put(p.id(), ticket);
        }
        synchronized (udpLock) {
            boolean mine;
            synchronized (waiting) {
                mine = Long.valueOf(ticket).equals(waiting.get(p.id()));
                if (mine) {
                    waiting.remove(p.id());
                }
            }
            if (!mine) {
                Sent last = lastSent.get(p.id());
                return new SendResult(null, last == null ? Collections.emptyList() : last.traffic,
                        last == null ? Collections.emptyList() : last.advisories, Transport.UDP, true, linkStatus());
            }
            ensureOpen();
            link.noteSend(clock.getAsLong());
            // A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
            if (link.rebindDue(clock.getAsLong()) && !rebind()) {
                return unanswered(true);
            }
            UdpTransport t = openIfNeeded();
            if (t == null) {
                return unanswered(true);
            }
            try {
                t.drain();
                t.send(datagram);
            } catch (IOException e) {
                UdpTransportFailure failure = UdpTransportFailure.classify(e);
                if (failure.isOffline()) {
                    warn(failure.getMessage());
                    return unanswered(true);
                }
                if (failure.isDeadSocket()) {
                    // The socket itself is gone (the system closed it): a fresh one at once, outside the backoff.
                    // This send counts as unanswered; the next one goes out on the new socket.
                    warn(failure.getMessage());
                    replaceTransport();
                    return unanswered(false);
                }
                throw new TransportException("UDP " + udpHost + ":" + udpPort + ": " + failure.getMessage(), e);
            }
            Map<Integer, Codec.Reply> replies = new TreeMap<>();
            Integer total = null;
            long deadline = clock.getAsLong() + udpReplyTimeout.toNanos();
            while (total == null || replies.size() < total) {
                long remaining = (deadline - clock.getAsLong() + 999_999) / 1_000_000;
                if (remaining <= 0) {
                    break;
                }
                byte[] data;
                try {
                    data = t.receive((int) Math.min(Integer.MAX_VALUE, remaining));
                } catch (IOException e) {
                    LOG.log(System.Logger.Level.DEBUG, "UDP receive failed: {0}", e.toString());
                    data = null;
                }
                if (data == null) {
                    break;
                }
                Codec.Reply reply;
                try {
                    reply = Codec.decodeReply(data);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.DEBUG, "ignored a datagram that is not a reply");
                    continue;
                }
                if (reply.refusal != null) {
                    // A refusal is a reply: the link works. A revoked key is told apart for the app.
                    changed(link.noteReply(clock.getAsLong(), "key_revoked".equals(reply.refusal.reason())));
                    throw new RefusedException(reply.refusal);
                }
                replies.put(reply.index, reply);
                total = reply.total;
            }
            if (replies.isEmpty()) {
                return unanswered(true);
            }
            changed(link.noteReply(clock.getAsLong(), false));
            List<TrafficItem> traffic = new ArrayList<>();
            for (Codec.Reply r : replies.values()) {
                traffic.addAll(r.items);
            }
            // The datagrams keep an advisory among the items, told apart by its type: apart here, as over HTTPS.
            List<TrafficItem> advisories = new ArrayList<>();
            TrafficItem.apart(traffic, advisories);
            return new SendResult(true, traffic, advisories, Transport.UDP, false, linkStatus());
        }
    }

    /**
     * The outcome of a send that got no reply: counted, never an error. When this unanswered send is the one that
     * makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so the next
     * position goes out on a fresh one without waiting for another send. Called under {@code udpLock}.
     */
    private SendResult unanswered(boolean recover) {
        changed(link.noteUnanswered(clock.getAsLong()));
        if (recover && link.rebindDue(clock.getAsLong())) {
            rebind();
        }
        return new SendResult(null, Collections.emptyList(), Transport.UDP, false, linkStatus());
    }

    /** A rebind decided by the supervisor: counted for the backoff, then the flow is replaced. */
    private boolean rebind() {
        link.noteRebind(clock.getAsLong(), jitter.applyAsDouble(linkSupervision.rebindJitter().toNanos() / 1e9));
        return replaceTransport();
    }

    /** Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new. */
    private boolean replaceTransport() {
        if (udp != null) {
            udp.close();
            udp = null;
        }
        return openIfNeeded() != null;
    }

    /**
     * The current flow, or a new one when there is none. An open that fails or overruns the rebind limit leaves no
     * flow: the send counts as unanswered and the next attempt follows the backoff.
     */
    private UdpTransport openIfNeeded() {
        if (udp != null) {
            return udp;
        }
        BiFunction<String, Integer, UdpTransport> factory = transportFactory;
        UdpTransport opened = LinkSupervisor.openWithin(linkSupervision.rebindTimeout(),
                () -> factory.apply(udpHost, udpPort), failure -> warn(failure.getMessage()));
        udp = opened;
        return opened;
    }

    private void changed(LinkState state) {
        if (state != null) {
            observer.stateChanged(state);
        }
    }

    private void warn(String message) {
        if (link.shouldWarn(clock.getAsLong())) {
            LOG.log(System.Logger.Level.WARNING, message);
            observer.warning(message);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("this client is closed");
        }
    }

    // ------------------------------------------------------------ builder

    /** Options of a {@link SafeSkyNetworkClient}. Every option has a default. */
    public static final class Builder {
        private final String apiKey;
        private Transport transport = Transport.UDP;
        private UdpLayout udpLayout = UdpLayout.BINARY;
        private String baseUrl;
        private String udpHost;
        private int udpPort;
        private Duration timeout = Duration.ofSeconds(10);
        private Duration udpReplyTimeout = Duration.ofMillis(1500);
        private int maxRetries = 3;
        private Duration minInterval = Duration.ofSeconds(1);
        private LinkSupervisionOptions linkSupervision = LinkSupervisionOptions.defaults();

        private Builder(String apiKey) {
            this.apiKey = apiKey;
        }

        /** {@link Transport#UDP} (default, for devices in the air) or {@link Transport#HTTPS} (for servers). */
        public Builder transport(Transport transport) {
            this.transport = Objects.requireNonNull(transport, "transport");
            return this;
        }

        /** {@link UdpLayout#BINARY} (default, the smallest datagram) or {@link UdpLayout#TEXT} (readable). */
        public Builder udpLayout(UdpLayout udpLayout) {
            this.udpLayout = Objects.requireNonNull(udpLayout, "udpLayout");
            return this;
        }

        /** Overrides the HTTPS address, for example {@code http://localhost:8090} for a local API. */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** Overrides the UDP address, for a local API. */
        public Builder udpAddress(String host, int port) {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("udp port: 1 to 65535");
            }
            this.udpHost = Objects.requireNonNull(host, "host");
            this.udpPort = port;
            return this;
        }

        /** How long to wait for an HTTPS answer, 10 seconds by default. */
        public Builder timeout(Duration timeout) {
            this.timeout = positive(timeout, "timeout");
            return this;
        }

        /** How long to wait for the UDP replies, 1.5 seconds by default. */
        public Builder udpReplyTimeout(Duration udpReplyTimeout) {
            this.udpReplyTimeout = positive(udpReplyTimeout, "udpReplyTimeout");
            return this;
        }

        /** Retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error. 3 by default. */
        public Builder maxRetries(int maxRetries) {
            if (maxRetries < 0) {
                throw new IllegalArgumentException("maxRetries: 0 or more");
            }
            this.maxRetries = maxRetries;
            return this;
        }

        /** Time between two positions of the same aircraft, 1 second by default. Faster ones are not sent. */
        public Builder minInterval(Duration minInterval) {
            Objects.requireNonNull(minInterval, "minInterval");
            if (minInterval.isNegative()) {
                throw new IllegalArgumentException("minInterval: 0 or more");
            }
            this.minInterval = minInterval;
            return this;
        }

        /** The parameters of link supervision (specification 4.8); the defaults are those of the specification. */
        public Builder linkSupervision(LinkSupervisionOptions linkSupervision) {
            this.linkSupervision = Objects.requireNonNull(linkSupervision, "linkSupervision");
            return this;
        }

        /**
         * The client.
         *
         * @throws IllegalArgumentException when the key starts with neither {@code ssn_test_} nor
         *                                  {@code ssn_live_}, or the base URL is not absolute
         */
        public SafeSkyNetworkClient build() {
            return new SafeSkyNetworkClient(this);
        }

        private static Duration positive(Duration d, String name) {
            Objects.requireNonNull(d, name);
            if (d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException(name + ": more than zero");
            }
            return d;
        }
    }
}
