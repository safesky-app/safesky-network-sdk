"""SS-HMAC signing (API specification 5.1 and 5.2).

The API key never travels. Two values are derived from it:

* the key identifier ``kid``: base64url, without padding, of the first 16 bytes of
  SHA-256("kid:" + key);
* a signing key per transport: HKDF-SHA256 of the key, salt ``safesky-hmac-salt-v1``,
  info ``auth-v1`` for HTTPS and ``udp-v1`` for UDP, 32 bytes. A UDP signature can
  therefore never be replayed as an HTTPS one.
"""

from __future__ import annotations

import base64
import hashlib
import hmac

SALT = b"safesky-hmac-salt-v1"
INFO_HTTP = b"auth-v1"
INFO_UDP = b"udp-v1"
ALGORITHM = "SS-HMAC-SHA256-V1"
UDP_SIGNATURE_BYTES = 16


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def kid_bytes(api_key: str) -> bytes:
    return hashlib.sha256(("kid:" + api_key).encode("utf-8")).digest()[:16]


def derive_kid(api_key: str) -> str:
    return b64url(kid_bytes(api_key))


def hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    """HKDF (RFC 5869) with SHA-256."""
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    okm, block, counter = b"", b"", 1
    while len(okm) < length:
        block = hmac.new(prk, block + info + bytes([counter]), hashlib.sha256).digest()
        okm += block
        counter += 1
    return okm[:length]


def derive_key(api_key: str, info: bytes) -> bytes:
    return hkdf_sha256(api_key.encode("utf-8"), SALT, info, 32)


def canonical_query(raw_query: str | None) -> str:
    """The raw query parameters sorted as strings, joined by ``&``."""
    if not raw_query:
        return ""
    return "&".join(sorted(raw_query.split("&")))


def canonical_request(method: str, path: str, raw_query: str | None, host: str, date: str, nonce: str,
                      body: bytes) -> str:
    return "\n".join([
        method.upper(),
        path,
        canonical_query(raw_query),
        "host:" + host,
        "x-ss-date:" + date,
        "x-ss-nonce:" + nonce,
        "",
        hashlib.sha256(body).hexdigest(),
    ])


def sign_http(signing_key: bytes, canonical: str) -> str:
    return base64.b64encode(hmac.new(signing_key, canonical.encode("utf-8"), hashlib.sha256).digest()).decode("ascii")


def sign_udp(signing_key: bytes, payload: bytes) -> bytes:
    """The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes."""
    return hmac.new(signing_key, payload, hashlib.sha256).digest()[:UDP_SIGNATURE_BYTES]


def authorization_header(kid: str, signature: str) -> str:
    return f"SS-HMAC Credential={kid}/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature={signature}"
