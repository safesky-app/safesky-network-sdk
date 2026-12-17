package app.safesky.network

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * SS-HMAC signing (API specification 5.1 and 5.2).
 *
 * The API key never travels. Two values are derived from it:
 *
 * * the key identifier `kid`: base64url, without padding, of the first 16 bytes of SHA-256("kid:" + key);
 * * a signing key per transport: HKDF-SHA256 of the key, salt `safesky-hmac-salt-v1`, info `auth-v1` for
 *   HTTPS and `udp-v1` for UDP, 32 bytes. A UDP signature can therefore never be replayed as an HTTPS one.
 */
internal object Signing {
    val SALT = "safesky-hmac-salt-v1".toByteArray(Charsets.US_ASCII)
    val INFO_HTTP = "auth-v1".toByteArray(Charsets.US_ASCII)
    val INFO_UDP = "udp-v1".toByteArray(Charsets.US_ASCII)
    const val ALGORITHM = "SS-HMAC-SHA256-V1"
    const val UDP_SIGNATURE_BYTES = 16

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun kidBytes(apiKey: String): ByteArray = sha256(("kid:$apiKey").toByteArray(Charsets.UTF_8)).copyOf(16)

    fun deriveKid(apiKey: String): String = Base64.encodeUrl(kidBytes(apiKey))

    /** HKDF (RFC 5869) with SHA-256. */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val okm = java.io.ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (okm.size() < length) {
            block = hmacSha256(prk, block + info + byteArrayOf(counter.toByte()))
            okm.write(block)
            counter++
        }
        return okm.toByteArray().copyOf(length)
    }

    fun deriveKey(apiKey: String, info: ByteArray): ByteArray =
        hkdfSha256(apiKey.toByteArray(Charsets.UTF_8), SALT, info, 32)

    /** The raw query parameters sorted as strings, joined by `&`. */
    fun canonicalQuery(rawQuery: String?): String {
        if (rawQuery.isNullOrEmpty()) return ""
        return rawQuery.split("&").sorted().joinToString("&")
    }

    fun canonicalRequest(method: String, path: String, rawQuery: String?, host: String, date: String,
                         nonce: String, body: ByteArray): String =
        listOf(
            method.uppercase(),
            path,
            canonicalQuery(rawQuery),
            "host:$host",
            "x-ss-date:$date",
            "x-ss-nonce:$nonce",
            "",
            hex(sha256(body)),
        ).joinToString("\n")

    fun signHttp(signingKey: ByteArray, canonical: String): String =
        Base64.encode(hmacSha256(signingKey, canonical.toByteArray(Charsets.UTF_8)))

    /** The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes. */
    fun signUdp(signingKey: ByteArray, payload: ByteArray): ByteArray =
        hmacSha256(signingKey, payload).copyOf(UDP_SIGNATURE_BYTES)

    fun authorizationHeader(kid: String, signature: String): String =
        "SS-HMAC Credential=$kid/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=$signature"

    private const val HEX = "0123456789abcdef"

    fun hex(data: ByteArray): String {
        val out = StringBuilder(data.size * 2)
        for (b in data) {
            val v = b.toInt() and 0xff
            out.append(HEX[v shr 4]).append(HEX[v and 0xf])
        }
        return out.toString()
    }
}

/**
 * Base64 with and without padding, standard and URL alphabets. `java.util.Base64` only exists from Android 8
 * (API level 26), so the library carries its own encoder.
 */
internal object Base64 {
    private const val STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** Standard alphabet, with padding (the HTTPS signature). */
    fun encode(data: ByteArray): String = encode(data, STANDARD, true)

    /** URL alphabet, without padding (the `kid` and the text UDP signature). */
    fun encodeUrl(data: ByteArray): String = encode(data, URL, false)

    private fun encode(data: ByteArray, alphabet: String, pad: Boolean): String {
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= data.size) {
            val n = ((data[i].toInt() and 0xff) shl 16) or ((data[i + 1].toInt() and 0xff) shl 8) or
                (data[i + 2].toInt() and 0xff)
            out.append(alphabet[(n shr 18) and 63]).append(alphabet[(n shr 12) and 63])
                .append(alphabet[(n shr 6) and 63]).append(alphabet[n and 63])
            i += 3
        }
        val rest = data.size - i
        if (rest == 1) {
            val n = (data[i].toInt() and 0xff) shl 16
            out.append(alphabet[(n shr 18) and 63]).append(alphabet[(n shr 12) and 63])
            if (pad) out.append("==")
        } else if (rest == 2) {
            val n = ((data[i].toInt() and 0xff) shl 16) or ((data[i + 1].toInt() and 0xff) shl 8)
            out.append(alphabet[(n shr 18) and 63]).append(alphabet[(n shr 12) and 63])
                .append(alphabet[(n shr 6) and 63])
            if (pad) out.append('=')
        }
        return out.toString()
    }
}
