package app.safesky.network;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The client against local stand ins that verify signatures as the API does. */
class ClientTest {

    static final String KEY = "ssn_test_unittest0000000000000000000000000000000000";
    static final TrafficItem OTHER = new TrafficItem("SN0123456789", 50.7, 4.4, 600, 1763200000L, 30.0, 90.0,
            "GLIDER", Status.AIRBORNE, null, null, null, 1500L);

    static Map<String, Object> otherJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", OTHER.id());
        m.put("latitude", OTHER.latitude());
        m.put("longitude", OTHER.longitude());
        m.put("altitude", OTHER.altitude());
        m.put("last_update", OTHER.lastUpdate());
        m.put("ground_speed", OTHER.groundSpeed());
        m.put("course", OTHER.course());
        m.put("aircraft_type", "GLIDER");
        m.put("status", "AIRBORNE");
        m.put("distance", OTHER.distance());
        return m;
    }

    /** An advisory as a UDP datagram carries it: among the items, told apart by its type, without its area. */
    static final TrafficItem ADVISORY = new TrafficItem("SA7C1E2B9D40", 50.843, 4.355, 120, 1763200000L, null, null,
            "UAV", Status.AIRBORNE, null, "Bridge survey", "ADVISORY", 3100L);

    static Map<String, Object> areaJson() {
        Map<String, Object> area = new LinkedHashMap<>();
        area.put("type", "Polygon");
        area.put("coordinates", Collections.singletonList(Arrays.asList(Arrays.asList(4.35, 50.84),
                Arrays.asList(4.36, 50.84), Arrays.asList(4.36, 50.85), Arrays.asList(4.35, 50.84))));
        return area;
    }

    /** The same advisory as an HTTPS answer carries it, with its {@code advisory} object. */
    static Map<String, Object> advisoryJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ADVISORY.id());
        m.put("latitude", ADVISORY.latitude());
        m.put("longitude", ADVISORY.longitude());
        m.put("altitude", ADVISORY.altitude());
        m.put("last_update", ADVISORY.lastUpdate());
        m.put("aircraft_type", "UAV");
        m.put("status", "AIRBORNE");
        m.put("call_sign", ADVISORY.callSign());
        m.put("transponder_type", "ADVISORY");
        m.put("distance", ADVISORY.distance());
        Map<String, Object> advisory = new LinkedHashMap<>();
        advisory.put("radius", 450);
        advisory.put("remarks", "Inspection of the bridge, 2 drones");
        advisory.put("area", areaJson());
        m.put("advisory", advisory);
        return m;
    }

    static Position.Builder position(String id) {
        return Position.builder().id(id).latitude(50.6943).longitude(4.3907).altitude(450).groundSpeed(42)
                .course(270).aircraftType(AircraftType.MOTORPLANE);
    }

    static Position position() {
        return position("unit-1").build();
    }

    // ------------------------------------------------------------ HTTP stand in

    static final class Answer {
        final int status;
        final Map<String, String> headers;
        final Function<Object, Object> body;

        Answer(int status, Map<String, String> headers, Function<Object, Object> body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        static Answer of(int status, Object body) {
            return new Answer(status, Collections.emptyMap(), any -> body);
        }

        static Answer of(int status, Map<String, String> headers, Object body) {
            return new Answer(status, headers, any -> body);
        }
    }

    static final class Seen {
        String method;
        String path;
        String query;
        boolean gzip;
        Object json;
        String nonce;
        Map<String, String> headers = new LinkedHashMap<>();
    }

    /** Verifies SS-HMAC like the server, then answers from the scenario of the test. */
    static final class FakeApi {
        final HttpServer server;
        volatile List<Answer> scenario = new ArrayList<>();
        final List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
        final Set<String> nonces = Collections.synchronizedSet(new HashSet<>());

        FakeApi() throws IOException {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v1/network/health", this::health);
            server.createContext("/v1/", this::handle);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void health(HttpExchange ex) throws IOException {
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("ok", true);
            answer.put("backend", "stand-in");
            answer.put("udp_port", 52100);
            send(ex, 200, Collections.emptyMap(), Json.write(answer).getBytes(StandardCharsets.UTF_8));
        }

        private void handle(HttpExchange ex) throws IOException {
            byte[] body = ex.getRequestBody().readAllBytes();
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String host = ex.getRequestHeaders().getFirst("Host");
            String date = ex.getRequestHeaders().getFirst("X-SS-Date");
            String nonce = ex.getRequestHeaders().getFirst("X-SS-Nonce");
            String authorization = ex.getRequestHeaders().getFirst("Authorization");
            String canonical = Signing.canonicalRequest(ex.getRequestMethod(), path, query, host, date, nonce, body);
            String expected = Signing.signHttp(Signing.deriveKey(KEY, Signing.INFO_HTTP), canonical);
            boolean ok = authorization != null && authorization.contains("Signature=" + expected)
                    && authorization.contains("Credential=" + Signing.deriveKid(KEY) + "/v1")
                    && "SS-HMAC-SHA256-V1".equals(ex.getRequestHeaders().getFirst("X-SS-Alg"))
                    && date != null && date.matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d\\.\\d{3}Z")
                    && nonce != null && nonces.add(nonce);
            boolean gzip = "gzip".equals(ex.getRequestHeaders().getFirst("Content-Encoding"));
            byte[] decoded = gzip ? new GZIPInputStream(new ByteArrayInputStream(body)).readAllBytes() : body;
            Seen s = new Seen();
            s.method = ex.getRequestMethod();
            s.path = path;
            s.query = query == null ? "" : query;
            s.gzip = gzip;
            s.json = decoded.length > 0 ? Json.read(new String(decoded, StandardCharsets.UTF_8)) : null;
            s.nonce = nonce;
            for (String name : Arrays.asList("User-Agent", "Accept-Encoding", "Content-Type")) {
                s.headers.put(name, ex.getRequestHeaders().getFirst(name));
            }
            seen.add(s);
            Answer a;
            Object answer;
            if (!ok) {
                Map<String, Object> refusal = new LinkedHashMap<>();
                refusal.put("reason", "signature");
                refusal.put("field", null);
                refusal.put("message", "bad signature");
                a = Answer.of(401, refusal);
                answer = refusal;
            } else {
                a = scenario.get(Math.min(seen.size() - 1, scenario.size() - 1));
                answer = a.body.apply(s.json);
            }
            byte[] data = Json.write(answer).getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>(a.headers);
            String accept = ex.getRequestHeaders().getFirst("Accept-Encoding");
            if (accept != null && accept.contains("gzip") && data.length > 1024) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (GZIPOutputStream z = new GZIPOutputStream(out)) {
                    z.write(data);
                }
                data = out.toByteArray();
                headers.put("Content-Encoding", "gzip");
            }
            send(ex, a.status, headers, data);
        }

        private static void send(HttpExchange ex, int status, Map<String, String> headers, byte[] data)
                throws IOException {
            headers.forEach((k, val) -> ex.getResponseHeaders().add(k, val));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, data.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        }
    }

    // ------------------------------------------------------------ UDP stand in

    /** Verifies the UDP signature and replies with two datagrams, as the API cuts long replies. */
    static final class FakeUdp extends Thread {
        final DatagramSocket socket;
        final List<byte[]> received = Collections.synchronizedList(new ArrayList<>());
        volatile String mode = "reply";

        FakeUdp() throws IOException {
            super("fake-udp");
            setDaemon(true);
            socket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        }

        int port() {
            return socket.getLocalPort();
        }

        @Override
        public void run() {
            byte[] udpKey = Signing.deriveKey(KEY, Signing.INFO_UDP);
            byte[] buffer = new byte[65535];
            while (true) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (IOException e) {
                    return;
                }
                byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
                received.add(data);
                if (mode.equals("silent")) {
                    continue;
                }
                try {
                    if (Codec.startsWith(data, Codec.BINARY_PREFIX)) {
                        byte[] kid = Arrays.copyOfRange(data, 4, 20);
                        byte[] signature = Arrays.copyOfRange(data, 20, 36);
                        byte[] payload = Arrays.copyOfRange(data, 36, data.length);
                        if (!Arrays.equals(Signing.kidBytes(KEY), kid)
                                || !Arrays.equals(Signing.signUdp(udpKey, payload), signature)) {
                            continue;
                        }
                        if (mode.equals("refuse")) {
                            reply(Codec.encodeBinaryRefusal(new Refusal(422, "units", "altitude", "metres")), packet);
                            continue;
                        }
                        if (mode.equals("late")) {
                            reply(Codec.encodeBinaryReply(1, 2, Collections.singletonList(OTHER)), packet);
                            byte[] late = Codec.encodeBinaryReply(2, 2, Collections.singletonList(OTHER));
                            java.net.SocketAddress to = packet.getSocketAddress();
                            Thread t = new Thread(() -> {
                                try {
                                    Thread.sleep(400);
                                    socket.send(new DatagramPacket(late, late.length, to));
                                } catch (Exception ignored) {
                                    // the test ended
                                }
                            });
                            t.setDaemon(true);
                            t.start();
                            continue;
                        }
                        if (mode.equals("advisory")) {
                            // An advisory among the aircraft, as the datagrams carry it.
                            reply(Codec.encodeBinaryReply(1, 1, Arrays.asList(OTHER, ADVISORY)), packet);
                            continue;
                        }
                        for (int i = 1; i <= 2; i++) {
                            reply(Codec.encodeBinaryReply(i, 2, Collections.singletonList(OTHER)), packet);
                        }
                    } else {
                        String text = new String(data, StandardCharsets.US_ASCII);
                        int newline = text.indexOf('\n');
                        String[] head = text.substring(0, newline).split(" ");
                        byte[] payload = text.substring(newline + 1).getBytes(StandardCharsets.US_ASCII);
                        if (!head[1].equals(Signing.deriveKid(KEY))
                                || !Signing.b64url(Signing.signUdp(udpKey, payload)).equals(head[2])) {
                            continue;
                        }
                        String row = "[[\"" + OTHER.id() + "\",50.7,4.4,600,1763200000,30,90,1,\"A\",null,null,null,"
                                + "1500]" + (mode.equals("advisory")
                                ? ",[\"" + ADVISORY.id() + "\",50.843,4.355,120,1763200000,null,null,5,\"A\",null,"
                                + "\"Bridge survey\",\"ADVISORY\",3100]" : "") + "]";
                        reply(("SSN1 OK 1/1\n" + row).getBytes(StandardCharsets.US_ASCII), packet);
                    }
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void reply(byte[] data, DatagramPacket to) throws IOException {
            socket.send(new DatagramPacket(data, data.length, to.getSocketAddress()));
        }
    }

    // ------------------------------------------------------------ fixtures

    static FakeApi api;
    static FakeUdp udp;
    SafeSkyNetworkClient client;

    @BeforeAll
    static void start() throws IOException {
        api = new FakeApi();
        udp = new FakeUdp();
        udp.start();
    }

    @AfterAll
    static void stop() {
        api.server.stop(0);
        udp.socket.close();
    }

    @BeforeEach
    void setUp() {
        api.seen.clear();
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("accepted", true);
        ok.put("traffic", Collections.singletonList(otherJson()));
        api.scenario = Collections.singletonList(Answer.of(200, ok));
        udp.mode = "reply";
        udp.received.clear();
        client = builder().build();
    }

    SafeSkyNetworkClient.Builder builder() {
        return SafeSkyNetworkClient.builder(KEY).baseUrl(api.baseUrl()).udpAddress("127.0.0.1", udp.port())
                .udpReplyTimeout(Duration.ofMillis(500)).minInterval(Duration.ofMillis(200));
    }

    @AfterEach
    void tearDown() {
        client.close();
    }

    static Map<String, Object> refusal(String reason, String field, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", reason);
        m.put("field", field);
        m.put("message", message);
        return m;
    }

    static Map<String, Object> trafficAnswer(List<Object> traffic, Map<String, Object> limits) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("traffic", traffic);
        m.put("limits", limits);
        return m;
    }

    // ------------------------------------------------------------ tests

    @Test
    void keyPrefixPicksTheAddresses() {
        try (SafeSkyNetworkClient sandbox = SafeSkyNetworkClient.builder(KEY).build();
             SafeSkyNetworkClient live = SafeSkyNetworkClient.builder("ssn_live_x").build()) {
            assertEquals("https://sandbox-api.safesky-network.com", sandbox.baseUrl());
            assertEquals("sandbox-udp.safesky-network.com", sandbox.udpHost());
            assertEquals("https://api.safesky-network.com", live.baseUrl());
            assertEquals("udp.safesky-network.com", live.udpHost());
            assertEquals(52100, live.udpPort());
        }
        assertThrows(IllegalArgumentException.class, () -> SafeSkyNetworkClient.builder("sk_live_enterprise").build());
        assertThrows(IllegalArgumentException.class, () -> SafeSkyNetworkClient.builder(null).build());
    }

    @Test
    void defaults() {
        try (SafeSkyNetworkClient c = SafeSkyNetworkClient.builder(KEY).build()) {
            assertEquals(Transport.UDP, c.transport());
            assertEquals(UdpLayout.BINARY, c.udpLayout());
            assertEquals(Duration.ofSeconds(10), c.timeout());
            assertEquals(Duration.ofMillis(1500), c.udpReplyTimeout());
            assertEquals(3, c.maxRetries());
            assertEquals(Duration.ofSeconds(1), c.minInterval());
        }
    }

    @Test
    void httpsPositionIsSignedAndReturnsTraffic() {
        SendResult result = client.sendPosition(position(), Transport.HTTPS, 5000, null);
        assertEquals(Boolean.TRUE, result.accepted());
        assertEquals(Transport.HTTPS, result.transport());
        assertEquals("SN0123456789", result.traffic().get(0).id());
        assertEquals(AircraftType.GLIDER, result.traffic().get(0).aircraftType());
        assertEquals(Long.valueOf(1500), result.traffic().get(0).distance());
        Seen s = api.seen.get(0);
        assertEquals("POST", s.method);
        assertEquals("/v1/positions", s.path);
        assertEquals("radius=5000", s.query);
        Map<String, Object> body = Json.map(s.json);
        assertEquals("MOTORPLANE", body.get("aircraft_type"));
        assertEquals("AIRBORNE", body.get("status"));
        assertTrue(body.get("last_update") instanceof Long, "last_update is an integer");
        long now = System.currentTimeMillis() / 1000;
        assertTrue(Math.abs(now - (Long) body.get("last_update")) <= 2);
        assertEquals("safesky-network-java/0.3.0", s.headers.get("User-Agent"));
        assertEquals("gzip", s.headers.get("Accept-Encoding"));
        assertEquals("application/json", s.headers.get("Content-Type"));
        assertFalse(s.gzip, "a small body is not gzipped");
    }

    @Test
    void httpsAdvisoriesComeApartWithTheirArea() {
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("accepted", true);
        ok.put("traffic", Collections.singletonList(otherJson()));
        ok.put("advisories", Collections.singletonList(advisoryJson()));
        api.scenario = Collections.singletonList(Answer.of(200, ok));
        SendResult result = client.sendPosition(position(), Transport.HTTPS, null, null);
        assertEquals(Boolean.TRUE, result.accepted());
        assertEquals(Collections.singletonList(OTHER), result.traffic());
        assertNull(result.traffic().get(0).advisory());
        assertEquals(1, result.advisories().size());
        TrafficItem advisory = result.advisories().get(0);
        assertTrue(advisory.isAdvisory());
        assertEquals(ADVISORY.id(), advisory.id());
        assertEquals(AircraftType.UAV, advisory.aircraftType());
        assertEquals(Long.valueOf(3100), advisory.distance());
        assertEquals(Integer.valueOf(450), advisory.advisory().radius());
        assertEquals("Inspection of the bridge, 2 drones", advisory.advisory().remarks());
        assertEquals("Polygon", advisory.advisory().area().get("type"));
        assertEquals(areaJson(), advisory.advisory().area());
        assertNotEquals(ADVISORY, advisory, "the area tells the HTTPS item from the UDP one");

        Map<String, Object> around = trafficAnswer(Collections.singletonList(otherJson()),
                Collections.singletonMap("radius", 20000));
        around.put("advisories", Collections.singletonList(advisoryJson()));
        api.scenario = Collections.singletonList(Answer.of(200, around));
        TrafficResult traffic = client.getTraffic(50.7, 4.4);
        assertEquals(Collections.singletonList(OTHER), traffic.traffic());
        assertEquals(1, traffic.advisories().size());
        assertEquals(Integer.valueOf(450), traffic.advisories().get(0).advisory().radius());
        assertEquals(20000L, traffic.limits().get("radius"));
    }

    @Test
    void anOlderServerMixesAdvisoriesIntoTheTrafficAndTheClientSplitsThem() {
        Map<String, Object> second = otherJson();
        second.put("id", "SECOND");
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("accepted", true);
        ok.put("traffic", Arrays.asList(otherJson(), advisoryJson(), second));
        api.scenario = Collections.singletonList(Answer.of(200, ok));
        SendResult result = client.sendPosition(position(), Transport.HTTPS, null, null);
        assertEquals(2, result.traffic().size());
        assertEquals(OTHER.id(), result.traffic().get(0).id());
        assertEquals("SECOND", result.traffic().get(1).id());
        assertEquals(1, result.advisories().size());
        assertEquals(ADVISORY.id(), result.advisories().get(0).id());
        assertEquals(Integer.valueOf(450), result.advisories().get(0).advisory().radius());

        api.scenario = Collections.singletonList(Answer.of(200,
                trafficAnswer(Arrays.asList(advisoryJson(), otherJson()), Collections.emptyMap())));
        TrafficResult box = client.getTrafficInBox(50.6, 4.3, 50.9, 4.6);
        assertEquals(Collections.singletonList(OTHER), box.traffic());
        assertEquals(ADVISORY.id(), box.advisories().get(0).id());
        assertFalse(box.traffic().stream().anyMatch(TrafficItem::isAdvisory));
    }

    @Test
    void aRefusalRaisesWithItsReasonAndIsNotRetried() {
        api.scenario = Collections.singletonList(Answer.of(422, refusal("units", "altitude", "metres AMSL")));
        RefusedException e = assertThrows(RefusedException.class,
                () -> client.sendPosition(position(), Transport.HTTPS));
        assertEquals("units", e.reason());
        assertEquals(422, e.status());
        assertEquals("altitude", e.field());
        assertEquals("metres AMSL", e.refusal().message());
        assertFalse(e instanceof RateLimitedException);
        assertEquals(1, api.seen.size());
    }

    @Test
    void status429WaitsAsAskedThenSucceedsWithANewNonce() {
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("max_radius", 50000);
        api.scenario = Arrays.asList(
                Answer.of(429, Collections.singletonMap("Retry-After", "1"), refusal("rate", null, "slow down")),
                Answer.of(200, trafficAnswer(Collections.emptyList(), limits)));
        long started = System.nanoTime();
        TrafficResult result = client.getTraffic(50.69, 4.39, 3000);
        assertTrue(System.nanoTime() - started >= 1_000_000_000L, "waited Retry-After");
        assertEquals(2, api.seen.size());
        assertNotEquals(api.seen.get(0).nonce, api.seen.get(1).nonce);
        assertEquals(50000L, result.limits().get("max_radius"));
        assertEquals("lat=50.69&lng=4.39&radius=3000", api.seen.get(1).query);
    }

    @Test
    void status429ThatPersistsRaisesRateLimited() {
        api.scenario = Collections.singletonList(
                Answer.of(429, Collections.singletonMap("Retry-After", "0"), refusal("rate", null, "slow down")));
        RateLimitedException e = assertThrows(RateLimitedException.class, () -> client.getTraffic(50.69, 4.39));
        assertEquals("rate", e.reason());
        assertEquals(Double.valueOf(0.0), e.retryAfter());
        assertEquals(client.maxRetries() + 1, api.seen.size());
    }

    @Test
    void status503IsRetriedThenSucceeds() {
        api.scenario = Arrays.asList(Answer.of(503, refusal("unavailable", null, "")),
                Answer.of(200, trafficAnswer(Collections.emptyList(), Collections.emptyMap())));
        client.getTraffic(50.69, 4.39);
        assertEquals(2, api.seen.size());
        assertNotEquals(api.seen.get(0).nonce, api.seen.get(1).nonce);
    }

    @Test
    void status503ThatPersistsRaisesATransportError() {
        api.scenario = Collections.singletonList(Answer.of(503, refusal("unavailable", null, "")));
        try (SafeSkyNetworkClient c = builder().maxRetries(1).build()) {
            assertThrows(TransportException.class, () -> c.getTraffic(50.69, 4.39));
        }
        assertEquals(2, api.seen.size());
    }

    @Test
    void anUnreachableApiRaisesATransportError() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort();
        }
        try (SafeSkyNetworkClient c = SafeSkyNetworkClient.builder(KEY).baseUrl("http://127.0.0.1:" + closedPort)
                .maxRetries(0).build()) {
            assertThrows(TransportException.class, () -> c.getTraffic(50.69, 4.39));
        }
    }

    @Test
    void boxQuery() {
        api.scenario = Collections.singletonList(
                Answer.of(200, trafficAnswer(Collections.emptyList(), Collections.emptyMap())));
        client.getTrafficInBox(50.6, 4.3, 50.9, 4.6);
        assertEquals("GET", api.seen.get(0).method);
        assertEquals("/v1/traffic", api.seen.get(0).path);
        assertEquals("bbox=4.3,50.6,4.6,50.9", api.seen.get(0).query);
    }

    @Test
    void ownIdsStayOutOfATrafficQuery() {
        api.scenario = Collections.singletonList(
                Answer.of(200, trafficAnswer(Collections.emptyList(), Collections.emptyMap())));
        client.getTraffic(50.69, 4.39, 3000, null, null, Collections.singletonList("OO-ABC"));
        assertEquals("lat=50.69&lng=4.39&radius=3000&id=OO-ABC", api.seen.get(0).query);
        client.getTrafficInBox(50.6, 4.3, 50.9, 4.6, null, null, Arrays.asList("OO-ABC", "OO-DEF"));
        assertEquals("bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF", api.seen.get(1).query);
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < SafeSkyNetworkClient.MAX_TRAFFIC_IDS + 1; i++) {
            tooMany.add("A" + i);
        }
        assertThrows(IllegalArgumentException.class, () -> client.getTraffic(50.69, 4.39, null, null, null, tooMany));
        assertThrows(IllegalArgumentException.class,
                () -> client.getTraffic(50.69, 4.39, null, null, null, Collections.singletonList("has,comma")));
        assertEquals(2, api.seen.size());
    }

    @Test
    void aGzippedAnswerIsDecompressed() {
        List<Object> many = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            many.add(otherJson());
        }
        api.scenario = Collections.singletonList(Answer.of(200, trafficAnswer(many, Collections.emptyMap())));
        assertEquals(30, client.getTraffic(50.69, 4.39).traffic().size());
    }

    @Test
    void largeBatchIsGzippedAndSplitBy500() {
        api.scenario = Collections.singletonList(new Answer(200, Collections.emptyMap(), body -> {
            List<Object> list = Json.list(body);
            Map<String, Object> r = refusal("cadence", null, "");
            r.put("index", 0);
            r.put("id", Json.map(list.get(0)).get("id"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("accepted", true);
            m.put("accepted_count", list.size() - 1);
            m.put("refused", Collections.singletonList(r));
            return m;
        }));
        List<Position> positions = new ArrayList<>();
        for (int i = 0; i < 620; i++) {
            positions.add(position("fleet-" + i).build());
        }
        BatchResult result = client.sendPositions(positions);
        assertEquals(2, api.seen.size());
        assertEquals(500, Json.list(api.seen.get(0).json).size());
        assertEquals(120, Json.list(api.seen.get(1).json).size());
        assertTrue(api.seen.get(0).gzip && api.seen.get(1).gzip);
        assertEquals(618, result.acceptedCount());
        assertEquals(0, result.refused().get(0).index());
        assertEquals(500, result.refused().get(1).index());
        assertEquals("fleet-500", result.refused().get(1).id());
        assertEquals("cadence", result.refused().get(1).reason());
    }

    @Test
    void udpBinaryCollectsEveryReplyDatagram() {
        SendResult result = client.sendPosition(position());
        assertEquals(Boolean.TRUE, result.accepted());
        assertEquals(Transport.UDP, result.transport());
        assertEquals(2, result.traffic().size());
        assertArrayEquals("SSN2".getBytes(StandardCharsets.US_ASCII), Arrays.copyOf(udp.received.get(0), 4));
        assertEquals(Long.valueOf(1500), result.traffic().get(0).distance());
        assertEquals(OTHER, result.traffic().get(0));
    }

    @Test
    void udpAdvisoriesAreSplitFromTheItemsOfTheReply() {
        udp.mode = "advisory";
        SendResult result = client.sendPosition(position("adv-1").build());
        assertEquals(Boolean.TRUE, result.accepted());
        assertEquals(Collections.singletonList(OTHER), result.traffic());
        assertEquals(1, result.advisories().size());
        TrafficItem advisory = result.advisories().get(0);
        assertEquals(ADVISORY.id(), advisory.id());
        assertEquals("ADVISORY", advisory.transponderType());
        assertEquals(AircraftType.UAV, advisory.aircraftType());
        assertEquals("Bridge survey", advisory.callSign());
        assertEquals(Long.valueOf(3100), advisory.distance());
        assertNull(advisory.advisory(), "a reply without the radius carries no advisory");
        // A position sent too soon replays the last traffic and the last advisories.
        SendResult again = client.sendPosition(position("adv-1").build());
        assertTrue(again.skipped());
        assertEquals(result.traffic(), again.traffic());
        assertEquals(result.advisories(), again.advisories());

        try (SafeSkyNetworkClient c = SafeSkyNetworkClient.builder(KEY).udpLayout(UdpLayout.TEXT)
                .udpAddress("127.0.0.1", udp.port()).udpReplyTimeout(Duration.ofMillis(500)).build()) {
            SendResult text = c.sendPosition(position("adv-2").build());
            assertEquals(Collections.singletonList(OTHER), text.traffic());
            assertEquals(1, text.advisories().size());
            assertEquals(ADVISORY.id(), text.advisories().get(0).id());
            assertEquals(AircraftType.UAV, text.advisories().get(0).aircraftType());
        }
    }

    @Test
    void udpTextLayout() {
        try (SafeSkyNetworkClient c = SafeSkyNetworkClient.builder(KEY).udpLayout(UdpLayout.TEXT)
                .udpAddress("127.0.0.1", udp.port()).udpReplyTimeout(Duration.ofMillis(500)).build()) {
            SendResult result = c.sendPosition(position("text-1").build());
            assertEquals(Boolean.TRUE, result.accepted());
            assertEquals(1, result.traffic().size());
            assertEquals(AircraftType.GLIDER, result.traffic().get(0).aircraftType());
        }
        assertTrue(new String(udp.received.get(0), StandardCharsets.US_ASCII).startsWith("SSN1 "));
    }

    @Test
    void udpSilenceIsNotAnError() {
        udp.mode = "silent";
        SendResult result = client.sendPosition(position("quiet-1").build());
        assertNull(result.accepted());
        assertFalse(result.answered());
        assertEquals(Collections.emptyList(), result.traffic());
        assertEquals(1, udp.received.size());
    }

    @Test
    void udpRefusalRaises() {
        udp.mode = "refuse";
        RefusedException e = assertThrows(RefusedException.class,
                () -> client.sendPosition(position("refused-1").build()));
        assertEquals("units", e.reason());
        assertEquals(422, e.status());
        assertEquals("altitude", e.field());
    }

    @Test
    void lateRepliesAreDroppedBeforeTheNextSend() throws Exception {
        // Part 2 of the first reply comes after the reply timeout: it must not be read as a reply to the next send.
        udp.mode = "late";
        try (SafeSkyNetworkClient c = builder().udpReplyTimeout(Duration.ofMillis(200)).build()) {
            SendResult first = c.sendPosition(position("late-1").build());
            assertEquals(Boolean.TRUE, first.accepted());
            assertEquals(1, first.traffic().size());
            Thread.sleep(400); // part 2 is now waiting in the socket
            udp.mode = "silent";
            SendResult second = c.sendPosition(position("late-2").build());
            assertNull(second.accepted());
        }
    }

    @Test
    void positionsFasterThanTheCadenceAreNotSent() throws InterruptedException {
        SendResult first = client.sendPosition(position("fast-1").build());
        SendResult second = client.sendPosition(position("fast-1").build());
        assertFalse(first.skipped());
        assertTrue(second.skipped());
        assertNull(second.accepted());
        assertEquals(first.traffic(), second.traffic());
        assertEquals(1, udp.received.size());
        Thread.sleep(1050); // last_update must move on by a second as well
        assertFalse(client.sendPosition(position("fast-1").build()).skipped());
        assertEquals(2, udp.received.size());
    }

    @Test
    void aFixThatIsNotNewerIsNotSent() throws InterruptedException {
        client.sendPosition(position("old-1").lastUpdate(1763200000L).build());
        Thread.sleep(250); // past minInterval
        assertTrue(client.sendPosition(position("old-1").lastUpdate(1763200000L).build()).skipped());
        assertEquals(1, udp.received.size());
    }

    @Test
    void typesTheApiRefusesAreCaughtBeforeSending() {
        // A drone sends its position like any other aircraft (specification 4.4).
        assertEquals(AircraftType.UAV, position("drone-1").aircraftType(AircraftType.UAV).build().aircraftType());
        for (AircraftType kind : Arrays.asList(AircraftType.MILITARY, AircraftType.STATIC_OBJECT,
                AircraftType.SLACKLINE)) {
            assertThrows(IllegalArgumentException.class, () -> position("t-1").aircraftType(kind).build());
        }
        assertEquals(Collections.emptyList(), udp.received);
        assertEquals(Collections.emptyList(), api.seen);
    }

    @Test
    void positionsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> position("").build());
        assertThrows(IllegalArgumentException.class, () -> position("with space").build());
        assertThrows(IllegalArgumentException.class, () -> position("abcdefghijklmnopqrstu").build());
        assertThrows(IllegalArgumentException.class, () -> position("café").build());
        assertThrows(IllegalArgumentException.class, () -> position("p").latitude(91).build());
        assertThrows(IllegalArgumentException.class, () -> position("p").longitude(-181).build());
        assertThrows(IllegalArgumentException.class, () -> position("p").latitude(Double.NaN).build());
        assertThrows(IllegalArgumentException.class, () -> position("p").rfIds("a", "b", "c", "d").build());
        assertThrows(IllegalArgumentException.class, () -> position("p").callSign("Zürich").build());
        assertThrows(IllegalArgumentException.class, () -> position("p").status(null).build());
        assertThrows(IllegalArgumentException.class,
                () -> Position.builder().id("p").latitude(50).longitude(4).build());
        position("abcdefghijklmnopqrst").rfIds("4B1A2C").callSign("OO-ABC").build();
    }

    @Test
    void aValueThatDoesNotFitTheBinaryLayoutIsRefusedBeforeSending() {
        assertThrows(IllegalArgumentException.class, () -> client.sendPosition(position("big-1").altitude(99999).build()));
        assertEquals(Collections.emptyList(), udp.received);
    }

    @Test
    void healthNeedsNoSignature() {
        Map<String, Object> health = client.health();
        assertEquals(Boolean.TRUE, health.get("ok"));
        assertEquals(52100L, health.get("udp_port"));
    }

    @Test
    void aClosedClientRefusesCalls() {
        client.close();
        assertThrows(IllegalStateException.class, () -> client.sendPosition(position()));
    }

    @Test
    void jsonRoundTrip() {
        Object value = Json.read("{\"a\":[1,-2.5,1e3,\"x\\u00e9\\n\",true,false,null],\"b\":{}}");
        assertEquals("{\"a\":[1,-2.5,1000,\"x\\u00e9\\n\",true,false,null],\"b\":{}}", Json.write(value));
        assertEquals("0.0001", Json.number(1e-4));
        assertEquals("100000000000000000000", Json.number(1e20));
        assertEquals("-12.4", Json.number(-12.4));
        assertThrows(IllegalArgumentException.class, () -> Json.read("[1,"));
        assertThrows(IllegalArgumentException.class, () -> Json.number(Double.NaN));
    }
}
