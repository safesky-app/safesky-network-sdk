/// SS-HMAC signing (API specification 5.1 and 5.2).
///
/// The API key never travels. Two values are derived from it:
///
/// * the key identifier `kid`: base64url, without padding, of the first 16 bytes of SHA-256("kid:" + key);
/// * a signing key per transport: HKDF-SHA256 of the key, salt `safesky-hmac-salt-v1`, info `auth-v1` for
///   HTTPS and `udp-v1` for UDP, 32 bytes. A UDP signature can therefore never be replayed as an HTTPS one.
library;

import 'dart:convert';
import 'dart:typed_data';

import 'crypto.dart';

final List<int> salt = utf8.encode('safesky-hmac-salt-v1');
final List<int> infoHttp = utf8.encode('auth-v1');
final List<int> infoUdp = utf8.encode('udp-v1');
const String algorithm = 'SS-HMAC-SHA256-V1';
const int udpSignatureBytes = 16;

/// base64url without padding.
String b64url(List<int> data) => base64Url.encode(data).replaceAll('=', '');

/// The first 16 bytes of SHA-256("kid:" + key).
Uint8List kidBytes(String apiKey) => Uint8List.sublistView(sha256(utf8.encode('kid:$apiKey')), 0, 16);

/// The key identifier sent in the clear, in the Authorization header and in every datagram.
String deriveKid(String apiKey) => b64url(kidBytes(apiKey));

/// The signing key of one transport: [infoHttp] or [infoUdp].
Uint8List deriveKey(String apiKey, List<int> info) => hkdfSha256(utf8.encode(apiKey), salt, info, 32);

/// The raw query parameters sorted as strings, joined by `&`.
String canonicalQuery(String? rawQuery) {
  if (rawQuery == null || rawQuery.isEmpty) return '';
  // String.compareTo compares code units, as the API does (the query is ASCII once percent encoded).
  final parts = rawQuery.split('&')..sort();
  return parts.join('&');
}

/// The canonical request that the HTTPS signature covers. [body] is the body exactly as sent (after gzip).
String canonicalRequest(
    String method, String path, String? rawQuery, String host, String date, String nonce, List<int> body) {
  return [
    method.toUpperCase(),
    path,
    canonicalQuery(rawQuery),
    'host:$host',
    'x-ss-date:$date',
    'x-ss-nonce:$nonce',
    '',
    hex(sha256(body)),
  ].join('\n');
}

/// The HTTPS signature: base64, with padding, of HMAC-SHA256 of the canonical request.
String signHttp(List<int> signingKey, String canonical) =>
    base64.encode(hmacSha256(signingKey, utf8.encode(canonical)));

/// The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes.
Uint8List signUdp(List<int> signingKey, List<int> payload) =>
    Uint8List.sublistView(hmacSha256(signingKey, payload), 0, udpSignatureBytes);

/// The value of the Authorization header.
String authorizationHeader(String kid, String signature) =>
    'SS-HMAC Credential=$kid/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=$signature';
