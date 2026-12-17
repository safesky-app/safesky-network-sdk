package app.safesky.network;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * The two UDP layouts (API specification 5.2).
 *
 * <p>Text, {@code SSN1}: one ASCII header line {@code SSN1 <kid> <signature>}, then the position as a positional
 * JSON array. Binary, {@code SSN2}: {@code "SSN2" | kid (16 bytes) | signature (16 bytes) | payload}, big
 * endian, one byte lengths. The reference implementation is {@code BinaryUdpCodec} and {@code TextUdpCodec} in
 * the server; the shared test vectors ({@code sdk/test-vectors}) keep every implementation in agreement.
 */
final class Codec {

    static final byte[] TEXT_PREFIX = "SSN1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] BINARY_PREFIX = "SSN2".getBytes(StandardCharsets.US_ASCII);
    static final int REPLY_TRAFFIC = 0x01;
    static final int REPLY_REFUSAL = 0x02;

    static final int FLAG_CALL_SIGN = 0x01;
    static final int FLAG_VERTICAL_RATE = 0x02;
    static final int FLAG_ACCURACY = 0x04;
    static final int FLAG_ALTITUDE_ACCURACY = 0x08;
    static final int REPLY_FLAG_DISTANCE = 0x04;
    static final int REPLY_FLAG_TRANSPONDER = 0x08;
    static final int REPLY_FLAG_ADVISORY_RADIUS = 0x10;
    static final int RF_IDS_SHIFT = 4;

    private Codec() {
    }

    // ------------------------------------------------------------ positions

    static byte[] textPayload(Position p) {
        List<Object> row = new ArrayList<>(Arrays.asList(p.id(), p.latitude(), p.longitude(), p.altitude(),
                p.lastUpdate(), p.groundSpeed(), p.course(), p.aircraftType().code(),
                p.status() == Status.GROUNDED ? "G" : "A", p.verticalRate(), p.callSign(), p.rfIds()));
        // Trailing optional elements may be left out (elements 9 to 11).
        while (row.size() > 9 && row.get(row.size() - 1) == null) {
            row.remove(row.size() - 1);
        }
        return Json.write(row).getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] binaryPayload(Position p) {
        byte[] ident = ascii("id", p.id());
        byte[] callSign = p.callSign() != null ? ascii("callSign", p.callSign()) : null;
        List<String> rfIds = p.rfIds() == null ? Collections.emptyList()
                : p.rfIds().subList(0, Math.min(3, p.rfIds().size()));
        int flags = (callSign != null ? FLAG_CALL_SIGN : 0)
                | (p.verticalRate() != null ? FLAG_VERTICAL_RATE : 0)
                | (p.accuracy() != null ? FLAG_ACCURACY : 0)
                | (p.altitudeAccuracy() != null ? FLAG_ALTITUDE_ACCURACY : 0)
                | (rfIds.size() << RF_IDS_SHIFT);
        ByteArrayOutputStream out = new ByteArrayOutputStream(96);
        out.write(flags);
        string(out, ident);
        ByteBuffer b = ByteBuffer.allocate(20);
        b.putInt((int) ranged("latitude", Math.round(p.latitude() * 1e7), Integer.MIN_VALUE, Integer.MAX_VALUE));
        b.putInt((int) ranged("longitude", Math.round(p.longitude() * 1e7), Integer.MIN_VALUE, Integer.MAX_VALUE));
        b.putShort((short) ranged("altitude", Math.round(p.altitude()), Short.MIN_VALUE, Short.MAX_VALUE));
        b.putInt((int) (p.lastUpdate() & 0xFFFFFFFFL));
        b.putShort((short) ranged("groundSpeed", Math.round(p.groundSpeed() * 10), 0, 0xFFFF));
        b.putShort((short) ranged("course", Math.round(p.course() * 10), 0, 0xFFFF));
        b.put((byte) p.aircraftType().code());
        b.put((byte) (p.status() == Status.GROUNDED ? 0 : 1));
        out.write(b.array(), 0, b.position());
        if (p.verticalRate() != null) {
            short16(out, ranged("verticalRate", Math.round(p.verticalRate() * 10), Short.MIN_VALUE, Short.MAX_VALUE));
        }
        if (p.accuracy() != null) {
            short16(out, ranged("accuracy", Math.round(p.accuracy()), 0, 0xFFFF));
        }
        if (p.altitudeAccuracy() != null) {
            short16(out, ranged("altitudeAccuracy", Math.round(p.altitudeAccuracy()), 0, 0xFFFF));
        }
        if (callSign != null) {
            string(out, callSign);
        }
        for (String rf : rfIds) {
            string(out, ascii("rfIds", rf));
        }
        return out.toByteArray();
    }

    static byte[] textDatagram(String apiKey, Position p) {
        byte[] payload = textPayload(p);
        byte[] signature = Signing.signUdp(Signing.deriveKey(apiKey, Signing.INFO_UDP), payload);
        return textDatagram(Signing.deriveKid(apiKey), signature, payload);
    }

    static byte[] textDatagram(String kid, byte[] signature, byte[] payload) {
        byte[] header = ("SSN1 " + kid + " " + Signing.b64url(signature) + "\n").getBytes(StandardCharsets.US_ASCII);
        return concat(header, payload);
    }

    static byte[] binaryDatagram(String apiKey, Position p) {
        byte[] payload = binaryPayload(p);
        byte[] signature = Signing.signUdp(Signing.deriveKey(apiKey, Signing.INFO_UDP), payload);
        return binaryDatagram(Signing.kidBytes(apiKey), signature, payload);
    }

    static byte[] binaryDatagram(byte[] kid, byte[] signature, byte[] payload) {
        return concat(BINARY_PREFIX, kid, signature, payload);
    }

    // ------------------------------------------------------------ replies

    /** One reply datagram: part {@code index} of {@code total} with its aircraft, or a refusal. */
    static final class Reply {
        final int index;
        final int total;
        final List<TrafficItem> items;
        final Refusal refusal;

        Reply(int index, int total, List<TrafficItem> items, Refusal refusal) {
            this.index = index;
            this.total = total;
            this.items = items;
            this.refusal = refusal;
        }
    }

    static Reply decodeReply(byte[] data) {
        if (startsWith(data, BINARY_PREFIX)) {
            return decodeBinaryReply(data);
        }
        if (startsWith(data, TEXT_PREFIX)) {
            return decodeTextReply(data);
        }
        throw new IllegalArgumentException("not a SafeSky Network API reply");
    }

    static Reply decodeTextReply(byte[] data) {
        int newline = indexOf(data, (byte) '\n');
        String head = new String(data, 0, newline < 0 ? data.length : newline, StandardCharsets.US_ASCII);
        String body = newline < 0 ? "" : new String(data, newline + 1, data.length - newline - 1,
                StandardCharsets.UTF_8);
        String[] parts = head.trim().split("\\s+");
        if (parts.length >= 2 && parts[1].equals("ERR")) {
            Map<String, Object> d = Json.readObject(body);
            Integer status = Json.integer(d.get("status"));
            return new Reply(1, 1, Collections.emptyList(), new Refusal(status == null ? 400 : status,
                    Json.str(d, "reason"), Json.str(d, "field"), Json.str(d, "message")));
        }
        if (parts.length < 3 || !parts[1].equals("OK")) {
            throw new IllegalArgumentException("not a text reply");
        }
        String[] fraction = parts[2].split("/");
        if (fraction.length != 2) {
            throw new IllegalArgumentException("not a text reply");
        }
        int index = Integer.parseInt(fraction[0]);
        int total = Integer.parseInt(fraction[1]);
        List<TrafficItem> items = new ArrayList<>();
        if (!body.trim().isEmpty()) {
            for (Object row : Json.list(Json.read(body))) {
                items.add(itemFromRow(Json.list(row)));
            }
        }
        return new Reply(index, total, items, null);
    }

    private static TrafficItem itemFromRow(List<Object> row) {
        Object[] r = new Object[14];
        for (int i = 0; i < Math.min(14, row.size()); i++) {
            r[i] = row.get(i);
        }
        Integer code = Json.integer(r[7]);
        // A fourteenth element is an advisory's radius in metres (API specification 4.9, 5.2).
        Advisory advisory = r[13] instanceof Number ? new Advisory(((Number) r[13]).intValue(), null, null) : null;
        return new TrafficItem(r[0] == null ? null : String.valueOf(r[0]), Json.dbl(r[1]), Json.dbl(r[2]),
                Json.integer(r[3]), Json.lng(r[4]), Json.dbl(r[5]), Json.dbl(r[6]),
                AircraftType.fromCode(code == null ? 0 : code).name(),
                "G".equals(r[8]) ? Status.GROUNDED : Status.AIRBORNE, Json.dbl(r[9]),
                r[10] == null ? null : String.valueOf(r[10]), r[11] == null ? null : String.valueOf(r[11]),
                Json.lng(r[12]), advisory);
    }

    static Reply decodeBinaryReply(byte[] data) {
        if (!startsWith(data, BINARY_PREFIX)) {
            throw new IllegalArgumentException("not a binary reply");
        }
        try {
            ByteBuffer b = ByteBuffer.wrap(data);
            b.position(4);
            int kind = b.get() & 0xFF;
            if (kind == REPLY_REFUSAL) {
                int status = b.getShort() & 0xFFFF;
                String reason = string(b);
                String field = string(b);
                byte[] message = new byte[Math.min(b.getShort() & 0xFFFF, b.remaining())];
                b.get(message);
                return new Reply(1, 1, Collections.emptyList(), new Refusal(status, reason,
                        field.isEmpty() ? null : field, new String(message, StandardCharsets.UTF_8)));
            }
            if (kind != REPLY_TRAFFIC) {
                throw new IllegalArgumentException("unknown binary reply type " + kind);
            }
            int index = b.get() & 0xFF;
            int total = b.get() & 0xFF;
            int count = b.get() & 0xFF;
            List<TrafficItem> items = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String ident = string(b);
                double lat = b.getInt() / 1e7;
                double lng = b.getInt() / 1e7;
                int alt = b.getShort();
                long ts = b.getInt() & 0xFFFFFFFFL;
                double gs = (b.getShort() & 0xFFFF) / 10.0;
                double course = (b.getShort() & 0xFFFF) / 10.0;
                int code = b.get() & 0xFF;
                int status = b.get() & 0xFF;
                int flags = b.get() & 0xFF;
                Double verticalRate = (flags & FLAG_VERTICAL_RATE) != 0 ? b.getShort() / 10.0 : null;
                Long distance = (flags & REPLY_FLAG_DISTANCE) != 0 ? b.getInt() & 0xFFFFFFFFL : null;
                String callSign = (flags & FLAG_CALL_SIGN) != 0 ? string(b) : null;
                String transponder = (flags & REPLY_FLAG_TRANSPONDER) != 0 ? string(b) : null;
                // An advisory's radius in metres (API specification 4.9, 5.2), after the transponder type: a
                // reader that skipped it would misread every item after the advisory.
                Advisory advisory = (flags & REPLY_FLAG_ADVISORY_RADIUS) != 0
                        ? new Advisory(b.getShort() & 0xFFFF, null, null) : null;
                items.add(new TrafficItem(ident, lat, lng, alt, ts, gs, course, AircraftType.fromCode(code).name(),
                        status == 0 ? Status.GROUNDED : Status.AIRBORNE, verticalRate, callSign, transponder,
                        distance, advisory));
            }
            return new Reply(index, total, items, null);
        } catch (BufferUnderflowException e) {
            throw new IllegalArgumentException("truncated binary reply", e);
        }
    }

    // ------------------------------------------------------------ reply encoding, for tests and stand ins

    /**
     * Mirrors {@code BinaryUdpCodec.encodeReply} (the server): integer speeds, course and vertical rate, and the
     * radius of an advisory that has one (flag 0x10, capped at 65535 metres).
     */
    static byte[] encodeBinaryReply(int index, int total, List<TrafficItem> items) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(BINARY_PREFIX, 0, 4);
        out.write(REPLY_TRAFFIC);
        out.write(index);
        out.write(total);
        out.write(items.size());
        for (TrafficItem t : items) {
            byte[] ident = truncate(t.id().getBytes(StandardCharsets.US_ASCII), 20);
            byte[] callSign = t.callSign() != null ? truncate(t.callSign().getBytes(StandardCharsets.US_ASCII), 16) : null;
            byte[] transponder = t.transponderType() != null
                    ? truncate(t.transponderType().getBytes(StandardCharsets.US_ASCII), 12) : null;
            Integer radius = t.isAdvisory() && t.advisory() != null ? t.advisory().radius() : null;
            int flags = (callSign != null ? FLAG_CALL_SIGN : 0)
                    | (t.verticalRate() != null ? FLAG_VERTICAL_RATE : 0)
                    | (t.distance() != null ? REPLY_FLAG_DISTANCE : 0)
                    | (transponder != null ? REPLY_FLAG_TRANSPONDER : 0)
                    | (radius != null ? REPLY_FLAG_ADVISORY_RADIUS : 0);
            string(out, ident);
            ByteBuffer b = ByteBuffer.allocate(21);
            b.putInt((int) Math.round(t.latitude() * 1e7));
            b.putInt((int) Math.round(t.longitude() * 1e7));
            b.putShort((short) (t.altitude() == null ? 0 : t.altitude()));
            b.putInt((int) (t.lastUpdate() & 0xFFFFFFFFL));
            b.putShort((short) ((t.groundSpeed() == null ? 0 : t.groundSpeed().intValue()) * 10));
            b.putShort((short) ((t.course() == null ? 0 : t.course().intValue()) * 10));
            b.put((byte) t.aircraftType().code());
            b.put((byte) (t.status() == Status.GROUNDED ? 0 : 1));
            b.put((byte) flags);
            out.write(b.array(), 0, b.position());
            if (t.verticalRate() != null) {
                short16(out, t.verticalRate().intValue() * 10);
            }
            if (t.distance() != null) {
                ByteBuffer d = ByteBuffer.allocate(4).putInt((int) (long) t.distance());
                out.write(d.array(), 0, 4);
            }
            if (callSign != null) {
                string(out, callSign);
            }
            if (transponder != null) {
                string(out, transponder);
            }
            if (radius != null) {
                short16(out, Math.min(Math.max(radius, 0), 0xFFFF));
            }
        }
        return out.toByteArray();
    }

    static byte[] encodeBinaryRefusal(Refusal r) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(BINARY_PREFIX, 0, 4);
        out.write(REPLY_REFUSAL);
        short16(out, r.status());
        string(out, r.reason().getBytes(StandardCharsets.US_ASCII));
        string(out, (r.field() == null ? "" : r.field()).getBytes(StandardCharsets.US_ASCII));
        byte[] message = truncate(r.message().getBytes(StandardCharsets.UTF_8), 300);
        short16(out, message.length);
        out.write(message, 0, message.length);
        return out.toByteArray();
    }

    // ------------------------------------------------------------ helpers

    private static long ranged(String field, long value, long min, long max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(field + ": " + value + " does not fit the binary UDP layout ("
                    + min + " to " + max + " once scaled). Check the unit: altitude in metres above mean sea level, "
                    + "speeds in metres per second.");
        }
        return value;
    }

    private static byte[] ascii(String field, String s) {
        if (!s.chars().allMatch(c -> c < 0x80)) {
            throw new IllegalArgumentException(field + ": ASCII characters only");
        }
        byte[] raw = s.getBytes(StandardCharsets.US_ASCII);
        if (raw.length > 255) {
            throw new IllegalArgumentException(field + ": at most 255 characters");
        }
        return raw;
    }

    private static void string(ByteArrayOutputStream out, byte[] raw) {
        out.write(raw.length);
        out.write(raw, 0, raw.length);
    }

    private static String string(ByteBuffer b) {
        byte[] raw = new byte[b.get() & 0xFF];
        b.get(raw);
        return new String(raw, StandardCharsets.US_ASCII);
    }

    private static void short16(ByteArrayOutputStream out, long value) {
        out.write((int) (value >> 8) & 0xFF);
        out.write((int) value & 0xFF);
    }

    private static byte[] truncate(byte[] raw, int max) {
        return raw.length <= max ? raw : Arrays.copyOf(raw, max);
    }

    static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] data, byte value) {
        for (int i = 0; i < data.length; i++) {
            if (data[i] == value) {
                return i;
            }
        }
        return -1;
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] p : parts) {
            length += p.length;
        }
        byte[] out = new byte[length];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }
}
