package app.safesky.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The shared test vectors (API specification 4.7): every library and the server pass the same file. */
class VectorsTest {

    static final Path VECTORS = Paths.get("..", "test-vectors", "network-api-vectors.json");

    static Map<String, Object> load() {
        try {
            return Json.readObject(new String(Files.readAllBytes(VECTORS), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + VECTORS.toAbsolutePath(), e);
        }
    }

    private final Map<String, Object> v = load();

    private String s(String name) {
        return (String) v.get(name);
    }

    static byte[] unhex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    static Position position(Map<String, Object> d) {
        Position.Builder b = Position.builder()
                .id((String) d.get("id"))
                .latitude(Json.dbl(d.get("latitude")))
                .longitude(Json.dbl(d.get("longitude")))
                .altitude(Json.dbl(d.get("altitude")))
                .groundSpeed(Json.dbl(d.get("ground_speed")))
                .course(Json.dbl(d.get("course")))
                .aircraftType(AircraftType.valueOf((String) d.get("aircraft_type")))
                .status(Status.valueOf((String) d.get("status")))
                .lastUpdate(Json.lng(d.get("last_update")))
                .verticalRate(Json.dbl(d.get("vertical_rate")))
                .callSign((String) d.get("call_sign"))
                .accuracy(Json.dbl(d.get("accuracy")))
                .altitudeAccuracy(Json.dbl(d.get("altitude_accuracy")));
        if (d.get("rf_ids") != null) {
            List<String> rfIds = new java.util.ArrayList<>();
            for (Object o : Json.list(d.get("rf_ids"))) {
                rfIds.add((String) o);
            }
            b.rfIds(rfIds);
        }
        return b.build();
    }

    @Test
    void kidAndKeys() {
        assertEquals(s("kid"), Signing.deriveKid(s("key")));
        assertEquals(s("http_key_hex"), Signing.hex(Signing.deriveKey(s("key"), Signing.INFO_HTTP)));
        assertEquals(s("udp_key_hex"), Signing.hex(Signing.deriveKey(s("key"), Signing.INFO_UDP)));
    }

    @Test
    void canonicalRequestAndHttpSignature() {
        String canonical = Signing.canonicalRequest(s("method"), s("path"), s("query"), s("host"), s("date"),
                s("nonce"), s("body").getBytes(StandardCharsets.UTF_8));
        assertEquals(s("canonical_request"), canonical);
        assertEquals(s("http_signature"), Signing.signHttp(Signing.deriveKey(s("key"), Signing.INFO_HTTP), canonical));
    }

    @Test
    void udpSignature() {
        byte[] signature = Signing.signUdp(Signing.deriveKey(s("key"), Signing.INFO_UDP),
                s("body").getBytes(StandardCharsets.UTF_8));
        assertEquals(s("udp_signature"), Signing.b64url(signature));
    }

    @Test
    void queryIsSortedAsRawStrings() {
        assertEquals("a=2&b=1&lat=50", Signing.canonicalQuery("lat=50&b=1&a=2"));
        assertEquals("", Signing.canonicalQuery(""));
        assertEquals("", Signing.canonicalQuery(null));
    }

    @Test
    void textAndBinaryDatagrams() {
        byte[] udpKey = Signing.deriveKey(s("key"), Signing.INFO_UDP);
        List<Object> datagrams = Json.list(v.get("udp_datagrams"));
        assertEquals(2, datagrams.size());
        for (Object o : datagrams) {
            Map<String, Object> d = Json.map(o);
            String name = (String) d.get("name");
            Position p = position(Json.map(d.get("position")));
            byte[] text = Codec.textPayload(p);
            byte[] binary = Codec.binaryPayload(p);
            assertEquals(d.get("text_payload"), new String(text, StandardCharsets.US_ASCII), name);
            assertEquals(d.get("text_signature"), Signing.b64url(Signing.signUdp(udpKey, text)), name);
            assertEquals(d.get("text_datagram"),
                    new String(Codec.textDatagram(s("key"), p), StandardCharsets.US_ASCII), name);
            assertEquals(d.get("binary_payload_hex"), Signing.hex(binary), name);
            assertEquals(d.get("binary_signature_hex"), Signing.hex(Signing.signUdp(udpKey, binary)), name);
            assertEquals(d.get("binary_datagram_hex"), Signing.hex(Codec.binaryDatagram(s("key"), p)), name);
        }
    }

    @Test
    void binaryReplyDecodes() {
        Map<String, Object> r = Json.map(v.get("binary_reply"));
        Codec.Reply reply = Codec.decodeReply(unhex((String) r.get("hex")));
        assertEquals(Json.integer(r.get("index")), reply.index);
        assertEquals(Json.integer(r.get("total")), reply.total);
        assertNull(reply.refusal);
        List<Object> items = Json.list(r.get("items"));
        assertEquals(items.size(), reply.items.size());
        for (int i = 0; i < items.size(); i++) {
            assertEquals(TrafficItem.fromJson(Json.map(items.get(i))), reply.items.get(i));
        }
    }

    @Test
    void binaryReplyEncodesLikeTheServer() {
        Map<String, Object> r = Json.map(v.get("binary_reply"));
        List<TrafficItem> items = new java.util.ArrayList<>();
        for (Object o : Json.list(r.get("items"))) {
            items.add(TrafficItem.fromJson(Json.map(o)));
        }
        assertEquals(r.get("hex"), Signing.hex(Codec.encodeBinaryReply(1, 2, items)));
    }

    @Test
    void binaryRefusalDecodesAndEncodes() {
        Map<String, Object> r = Json.map(v.get("binary_refusal"));
        Refusal refusal = Codec.decodeReply(unhex((String) r.get("hex"))).refusal;
        assertEquals(Json.integer(r.get("status")), refusal.status());
        assertEquals(r.get("reason"), refusal.reason());
        assertEquals(r.get("field"), refusal.field());
        assertEquals(r.get("message"), refusal.message());
        assertEquals(r.get("hex"), Signing.hex(Codec.encodeBinaryRefusal(refusal)));
    }

    @Test
    void textReplyAndRefusalDecode() {
        Map<String, Object> t = Json.map(v.get("text_reply"));
        Codec.Reply reply = Codec.decodeReply(((String) t.get("datagram")).getBytes(StandardCharsets.UTF_8));
        assertEquals(1, reply.index);
        assertEquals(2, reply.total);
        List<Object> items = Json.list(t.get("items"));
        assertEquals(items.size(), reply.items.size());
        for (int i = 0; i < items.size(); i++) {
            assertEquals(TrafficItem.fromJson(Json.map(items.get(i))), reply.items.get(i));
        }
        String datagram = (String) Json.map(v.get("text_refusal")).get("datagram");
        Refusal refusal = Codec.decodeReply(datagram.getBytes(StandardCharsets.UTF_8)).refusal;
        assertEquals("units", refusal.reason());
        assertEquals("altitude", refusal.field());
        assertEquals(400, refusal.status());
    }

    @Test
    void advisoryRadiusDecodesInBothLayouts() {
        // An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1):
        // the advisory gets it, and the aircraft after it is read whole.
        for (String name : Arrays.asList("binary_advisory_reply", "text_advisory_reply")) {
            Map<String, Object> r = Json.map(v.get(name));
            byte[] raw = r.containsKey("hex") ? unhex((String) r.get("hex"))
                    : ((String) r.get("datagram")).getBytes(StandardCharsets.UTF_8);
            Codec.Reply reply = Codec.decodeReply(raw);
            assertNull(reply.refusal, name);
            List<Object> items = Json.list(r.get("items"));
            assertEquals(items.size(), reply.items.size(), name);
            for (int i = 0; i < items.size(); i++) {
                assertEquals(TrafficItem.fromJson(Json.map(items.get(i))), reply.items.get(i), name + " item " + i);
            }
            TrafficItem advisory = reply.items.get(1);
            assertTrue(advisory.isAdvisory(), name);
            assertEquals(Integer.valueOf(450), advisory.advisory().radius(), name);
            assertNull(advisory.advisory().remarks(), name);
            assertNull(advisory.advisory().area(), name);
            assertNull(reply.items.get(0).advisory(), name);
            assertNull(reply.items.get(2).advisory(), name);
            assertEquals("OO-XYZ", reply.items.get(2).callSign(), name);
            assertEquals(Long.valueOf(700), reply.items.get(2).distance(), name);
        }
    }

    @Test
    void advisoryRadiusEncodesLikeTheServer() {
        Map<String, Object> r = Json.map(v.get("binary_advisory_reply"));
        List<TrafficItem> items = new java.util.ArrayList<>();
        for (Object o : Json.list(r.get("items"))) {
            items.add(TrafficItem.fromJson(Json.map(o)));
        }
        assertEquals(r.get("hex"), Signing.hex(Codec.encodeBinaryReply(Json.integer(r.get("index")),
                Json.integer(r.get("total")), items)));
    }

    @Test
    void typeCodesAreFrozen() {
        assertEquals(19, AircraftType.values().length);
        assertEquals(7, AircraftType.MOTORPLANE.code());
        assertEquals(14, AircraftType.THREE_AXES_LIGHT_PLANE.code());
        assertEquals(18, AircraftType.SLACKLINE.code());
        assertEquals(5, AircraftType.UAV.code());
        assertEquals(AircraftType.UNKNOWN, AircraftType.fromCode(200));
        long sendable = java.util.Arrays.stream(AircraftType.values()).filter(AircraftType::isSendable).count();
        assertEquals(16, sendable);
    }
}
