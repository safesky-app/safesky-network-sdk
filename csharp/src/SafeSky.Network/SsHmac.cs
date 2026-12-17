using System.Security.Cryptography;
using System.Text;

namespace SafeSky.Network;

/// <summary>
/// SS-HMAC signing (API specification 5.1 and 5.2).
/// The API key never travels. Two values are derived from it: the key identifier <c>kid</c> (base64url,
/// without padding, of the first 16 bytes of SHA-256("kid:" + key)) and a signing key per transport
/// (HKDF-SHA256 of the key, salt <c>safesky-hmac-salt-v1</c>, info <c>auth-v1</c> for HTTPS and <c>udp-v1</c>
/// for UDP, 32 bytes). A UDP signature can therefore never be replayed as an HTTPS one.
/// </summary>
internal static class SsHmac
{
    internal static readonly byte[] Salt = Encoding.ASCII.GetBytes("safesky-hmac-salt-v1");
    internal static readonly byte[] InfoHttp = Encoding.ASCII.GetBytes("auth-v1");
    internal static readonly byte[] InfoUdp = Encoding.ASCII.GetBytes("udp-v1");
    internal const string Algorithm = "SS-HMAC-SHA256-V1";
    internal const int UdpSignatureBytes = 16;

    internal static string Base64Url(ReadOnlySpan<byte> data) =>
        Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');

    internal static byte[] KidBytes(string apiKey) =>
        SHA256.HashData(Encoding.UTF8.GetBytes("kid:" + apiKey))[..16];

    internal static string DeriveKid(string apiKey) => Base64Url(KidBytes(apiKey));

    /// <summary>HKDF (RFC 5869) with SHA-256, 32 bytes.</summary>
    internal static byte[] DeriveKey(string apiKey, byte[] info) =>
        HKDF.DeriveKey(HashAlgorithmName.SHA256, Encoding.UTF8.GetBytes(apiKey), 32, Salt, info);

    /// <summary>The raw query parameters sorted as strings, joined by <c>&amp;</c>.</summary>
    internal static string CanonicalQuery(string? rawQuery)
    {
        if (string.IsNullOrEmpty(rawQuery)) return "";
        var parts = rawQuery.Split('&');
        Array.Sort(parts, StringComparer.Ordinal);
        return string.Join("&", parts);
    }

    internal static string CanonicalRequest(string method, string path, string? rawQuery, string host, string date,
        string nonce, ReadOnlySpan<byte> body) =>
        string.Join("\n",
            method.ToUpperInvariant(),
            path,
            CanonicalQuery(rawQuery),
            "host:" + host,
            "x-ss-date:" + date,
            "x-ss-nonce:" + nonce,
            "",
            Convert.ToHexStringLower(SHA256.HashData(body)));

    internal static string SignHttp(byte[] signingKey, string canonical) =>
        Convert.ToBase64String(HMACSHA256.HashData(signingKey, Encoding.UTF8.GetBytes(canonical)));

    /// <summary>The UDP signature: HMAC-SHA256 of the exact payload bytes, truncated to 16 bytes.</summary>
    internal static byte[] SignUdp(byte[] signingKey, ReadOnlySpan<byte> payload) =>
        HMACSHA256.HashData(signingKey, payload)[..UdpSignatureBytes];

    internal static string AuthorizationHeader(string kid, string signature) =>
        $"SS-HMAC Credential={kid}/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature={signature}";
}
