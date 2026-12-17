package safeskynetwork

// SS-HMAC signing (API specification 5.1 and 5.2).
//
// The API key never travels. Two values are derived from it:
//
//   - the key identifier kid: base64url, without padding, of the first 16 bytes of SHA-256("kid:" + key);
//   - a signing key per transport: HKDF-SHA256 of the key, salt safesky-hmac-salt-v1, info auth-v1 for HTTPS
//     and udp-v1 for UDP, 32 bytes. A UDP signature can therefore never be replayed as an HTTPS one.

import (
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"sort"
	"strings"
)

const (
	hmacSalt          = "safesky-hmac-salt-v1"
	infoHTTP          = "auth-v1"
	infoUDP           = "udp-v1"
	algorithm         = "SS-HMAC-SHA256-V1"
	udpSignatureBytes = 16
)

func b64url(data []byte) string {
	return base64.RawURLEncoding.EncodeToString(data)
}

func kidBytes(apiKey string) []byte {
	sum := sha256.Sum256([]byte("kid:" + apiKey))
	return sum[:16]
}

func deriveKid(apiKey string) string {
	return b64url(kidBytes(apiKey))
}

func deriveKey(apiKey, info string) []byte {
	key, err := hkdf.Key(sha256.New, []byte(apiKey), []byte(hmacSalt), info, 32)
	if err != nil {
		panic("safeskynetwork: HKDF: " + err.Error()) // only for lengths above 255 * 32 bytes
	}
	return key
}

// canonicalQuery sorts the raw query parameters as strings and joins them with &.
func canonicalQuery(rawQuery string) string {
	if rawQuery == "" {
		return ""
	}
	parts := strings.Split(rawQuery, "&")
	sort.Strings(parts)
	return strings.Join(parts, "&")
}

func canonicalRequest(method, path, rawQuery, host, date, nonce string, body []byte) string {
	sum := sha256.Sum256(body)
	return strings.Join([]string{
		strings.ToUpper(method),
		path,
		canonicalQuery(rawQuery),
		"host:" + host,
		"x-ss-date:" + date,
		"x-ss-nonce:" + nonce,
		"",
		hex.EncodeToString(sum[:]),
	}, "\n")
}

func signHTTP(signingKey []byte, canonical string) string {
	mac := hmac.New(sha256.New, signingKey)
	mac.Write([]byte(canonical))
	return base64.StdEncoding.EncodeToString(mac.Sum(nil))
}

// signUDP is the UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes.
func signUDP(signingKey, payload []byte) []byte {
	mac := hmac.New(sha256.New, signingKey)
	mac.Write(payload)
	return mac.Sum(nil)[:udpSignatureBytes]
}

func authorizationHeader(kid, signature string) string {
	return "SS-HMAC Credential=" + kid + "/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=" + signature
}
