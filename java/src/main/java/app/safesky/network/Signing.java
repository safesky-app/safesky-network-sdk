package app.safesky.network;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * SS-HMAC signing (API specification 5.1 and 5.2).
 *
 * <p>The API key never travels. Two values are derived from it: the key identifier {@code kid}, base64url
 * without padding of the first 16 bytes of SHA-256("kid:" + key), and a signing key per transport, HKDF-SHA256
 * of the key with the salt {@code safesky-hmac-salt-v1} and the info {@code auth-v1} (HTTPS) or {@code udp-v1}
 * (UDP), 32 bytes. A UDP signature can therefore never be replayed as an HTTPS one.
 */
final class Signing {

    static final byte[] SALT = "safesky-hmac-salt-v1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] INFO_HTTP = "auth-v1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] INFO_UDP = "udp-v1".getBytes(StandardCharsets.US_ASCII);
    static final String ALGORITHM = "SS-HMAC-SHA256-V1";
    static final int UDP_SIGNATURE_BYTES = 16;

    private Signing() {
    }

    static String b64url(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte b : data) {
            out.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return out.toString();
    }

    static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    static byte[] kidBytes(String apiKey) {
        return Arrays.copyOf(sha256(("kid:" + apiKey).getBytes(StandardCharsets.UTF_8)), 16);
    }

    static String deriveKid(String apiKey) {
        return b64url(kidBytes(apiKey));
    }

    /** HKDF (RFC 5869) with SHA-256. */
    static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info, int length) {
        byte[] prk = hmacSha256(salt, ikm);
        ByteArrayOutputStream okm = new ByteArrayOutputStream();
        byte[] block = new byte[0];
        int counter = 1;
        while (okm.size() < length) {
            byte[] input = new byte[block.length + info.length + 1];
            System.arraycopy(block, 0, input, 0, block.length);
            System.arraycopy(info, 0, input, block.length, info.length);
            input[input.length - 1] = (byte) counter;
            block = hmacSha256(prk, input);
            okm.write(block, 0, block.length);
            counter++;
        }
        return Arrays.copyOf(okm.toByteArray(), length);
    }

    static byte[] deriveKey(String apiKey, byte[] info) {
        return hkdfSha256(apiKey.getBytes(StandardCharsets.UTF_8), SALT, info, 32);
    }

    /** The raw query parameters sorted as strings, joined by {@code &}. */
    static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        String[] parts = rawQuery.split("&", -1);
        Arrays.sort(parts);
        return String.join("&", parts);
    }

    static String canonicalRequest(String method, String path, String rawQuery, String host, String date,
                                   String nonce, byte[] body) {
        return String.join("\n",
                method.toUpperCase(java.util.Locale.ROOT),
                path,
                canonicalQuery(rawQuery),
                "host:" + host,
                "x-ss-date:" + date,
                "x-ss-nonce:" + nonce,
                "",
                hex(sha256(body)));
    }

    static String signHttp(byte[] signingKey, String canonical) {
        return Base64.getEncoder().encodeToString(hmacSha256(signingKey, canonical.getBytes(StandardCharsets.UTF_8)));
    }

    /** The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes. */
    static byte[] signUdp(byte[] signingKey, byte[] payload) {
        return Arrays.copyOf(hmacSha256(signingKey, payload), UDP_SIGNATURE_BYTES);
    }

    static String authorizationHeader(String kid, String signature) {
        return "SS-HMAC Credential=" + kid + "/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=" + signature;
    }
}
