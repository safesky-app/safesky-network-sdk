// SS-HMAC signing (API specification 5.1 and 5.2).
//
// The API key never travels. Two values are derived from it:
//
// * the key identifier `kid`: base64url, without padding, of the first 16 bytes of SHA-256("kid:" + key);
// * a signing key per transport: HKDF-SHA256 of the key, salt `safesky-hmac-salt-v1`, info `auth-v1` for HTTPS
//   and `udp-v1` for UDP, 32 bytes. A UDP signature can therefore never be replayed as an HTTPS one.

import { createHash, createHmac, hkdfSync } from 'node:crypto';

export const SALT = 'safesky-hmac-salt-v1';
export const INFO_HTTP = 'auth-v1';
export const INFO_UDP = 'udp-v1';
export const ALGORITHM = 'SS-HMAC-SHA256-V1';
export const UDP_SIGNATURE_BYTES = 16;

/** Base64url without padding. */
export function b64url(bytes) {
  return Buffer.from(bytes).toString('base64url');
}

/** The first 16 bytes of SHA-256("kid:" + key). */
export function kidBytes(apiKey) {
  return createHash('sha256').update('kid:' + apiKey, 'utf8').digest().subarray(0, 16);
}

/** The key identifier sent with every message. */
export function deriveKid(apiKey) {
  return b64url(kidBytes(apiKey));
}

/** The signing key of one transport: HKDF-SHA256, 32 bytes. `info` is INFO_HTTP or INFO_UDP. */
export function deriveKey(apiKey, info) {
  return Buffer.from(hkdfSync('sha256', Buffer.from(apiKey, 'utf8'), Buffer.from(SALT, 'utf8'),
    Buffer.from(info, 'utf8'), 32));
}

/** The raw query parameters sorted as strings, joined by `&`. */
export function canonicalQuery(rawQuery) {
  if (!rawQuery) return '';
  return rawQuery.split('&').sort().join('&');
}

/** The canonical request of an HTTPS call. `body` is the bytes as sent (after gzip). */
export function canonicalRequest(method, path, rawQuery, host, date, nonce, body) {
  return [
    method.toUpperCase(),
    path,
    canonicalQuery(rawQuery),
    'host:' + host,
    'x-ss-date:' + date,
    'x-ss-nonce:' + nonce,
    '',
    createHash('sha256').update(body ?? Buffer.alloc(0)).digest('hex'),
  ].join('\n');
}

/** The HTTPS signature: HMAC-SHA256 of the canonical request, base64 with padding. */
export function signHttp(signingKey, canonical) {
  return createHmac('sha256', signingKey).update(canonical, 'utf8').digest('base64');
}

/** The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes. */
export function signUdp(signingKey, payload) {
  return createHmac('sha256', signingKey).update(payload).digest().subarray(0, UDP_SIGNATURE_BYTES);
}

export function authorizationHeader(kid, signature) {
  return `SS-HMAC Credential=${kid}/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=${signature}`;
}
