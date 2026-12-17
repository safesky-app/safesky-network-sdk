using System.Text;
using System.Text.Json;

namespace SafeSky.Network.Tests;

/// <summary>The shared test vectors (API specification 4.7): every library and the server pass the same file.</summary>
public static class VectorTests
{
    private static readonly Lazy<JsonElement> Vectors = new(Load);

    /// <summary><c>sdk/test-vectors/network-api-vectors.json</c>, found by walking up from the test binary, or the
    /// path in <c>SAFESKY_NETWORK_VECTORS</c>.</summary>
    private static JsonElement Load()
    {
        var path = Environment.GetEnvironmentVariable("SAFESKY_NETWORK_VECTORS");
        if (path is null)
        {
            for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
            {
                var candidate = Path.Combine(dir.FullName, "test-vectors", "network-api-vectors.json");
                if (File.Exists(candidate))
                {
                    path = candidate;
                    break;
                }
            }
        }
        if (path is null) throw new FileNotFoundException("test-vectors/network-api-vectors.json not found");
        using var doc = JsonDocument.Parse(File.ReadAllBytes(path));
        return doc.RootElement.Clone();
    }

    private static string S(this JsonElement e, string name) => e.GetProperty(name).GetString()!;

    internal static Position PositionOf(JsonElement d) => new()
    {
        Id = d.S("id"),
        Latitude = d.GetProperty("latitude").GetDouble(),
        Longitude = d.GetProperty("longitude").GetDouble(),
        Altitude = d.GetProperty("altitude").GetDouble(),
        GroundSpeed = d.GetProperty("ground_speed").GetDouble(),
        Course = d.GetProperty("course").GetDouble(),
        AircraftType = d.S("aircraft_type"),
        Status = d.TryGetProperty("status", out var s) ? s.GetString()! : AircraftStatus.Airborne,
        LastUpdate = d.TryGetProperty("last_update", out var t) ? t.GetInt64() : null,
        VerticalRate = d.TryGetProperty("vertical_rate", out var vr) ? vr.GetDouble() : null,
        CallSign = d.TryGetProperty("call_sign", out var cs) ? cs.GetString() : null,
        RfIds = d.TryGetProperty("rf_ids", out var rf) ? rf.EnumerateArray().Select(x => x.GetString()!).ToList() : null,
        Accuracy = d.TryGetProperty("accuracy", out var a) ? a.GetDouble() : null,
        AltitudeAccuracy = d.TryGetProperty("altitude_accuracy", out var aa) ? aa.GetDouble() : null,
    };

    /// <summary>The expected item, read from the vector independently of the library's own reader.</summary>
    private static TrafficItem ItemOf(JsonElement d) => new()
    {
        Id = d.S("id"),
        Latitude = d.GetProperty("latitude").GetDouble(),
        Longitude = d.GetProperty("longitude").GetDouble(),
        Altitude = d.GetProperty("altitude").GetInt32(),
        LastUpdate = d.GetProperty("last_update").GetInt64(),
        GroundSpeed = d.GetProperty("ground_speed").GetDouble(),
        Course = d.GetProperty("course").GetDouble(),
        AircraftType = d.S("aircraft_type"),
        Status = d.S("status"),
        VerticalRate = d.TryGetProperty("vertical_rate", out var vr) ? vr.GetDouble() : null,
        CallSign = d.TryGetProperty("call_sign", out var cs) ? cs.GetString() : null,
        TransponderType = d.TryGetProperty("transponder_type", out var tt) ? tt.GetString() : null,
        Distance = d.TryGetProperty("distance", out var di) ? di.GetInt32() : null,
        Advisory = d.TryGetProperty("advisory", out var ad)
            ? new Advisory(ad.GetProperty("radius").GetInt32(), null, null)
            : null,
    };

    private static void ItemsEqual(JsonElement expected, IReadOnlyList<TrafficItem> got, string what)
    {
        var e = expected.EnumerateArray().Select(ItemOf).ToList();
        Assert.Equal(e.Count, got.Count, what + " count");
        for (var i = 0; i < e.Count; i++) Assert.Equal(e[i], got[i], $"{what} item {i}");
    }

    public static IEnumerable<(string, Func<Task>)> All() =>
    [
        ("vectors: kid and keys", Sync(KidAndKeys)),
        ("vectors: canonical request and HTTPS signature", Sync(CanonicalRequestAndHttpSignature)),
        ("vectors: UDP signature", Sync(UdpSignature)),
        ("vectors: query is sorted as raw strings", Sync(QueryIsSortedAsRawStrings)),
        ("vectors: HTTPS body of the vector position", Sync(HttpsBody)),
        ("vectors: text and binary datagrams", Sync(TextAndBinaryDatagrams)),
        ("vectors: binary reply decodes (and the stand in encodes it)", Sync(BinaryReplyDecodes)),
        ("vectors: binary refusal decodes (and the stand in encodes it)", Sync(BinaryRefusalDecodes)),
        ("vectors: text reply and refusal decode", Sync(TextReplyAndRefusalDecode)),
        ("vectors: an advisory's radius decodes in both layouts (and the stand in encodes it)", Sync(AdvisoryRadiusDecodesInBothLayouts)),
        ("vectors: type codes are frozen", Sync(TypeCodesAreFrozen)),
        ("codec: numbers are written as the reference writes them", Sync(NumbersAreWrittenAsTheReference)),
        ("codec: rounding is half up", Sync(RoundingIsHalfUp)),
    ];

    private static Func<Task> Sync(Action a) => () =>
    {
        a();
        return Task.CompletedTask;
    };

    private static void KidAndKeys()
    {
        var v = Vectors.Value;
        Assert.Equal(v.S("kid"), SsHmac.DeriveKid(v.S("key")), "kid");
        Assert.Equal(v.S("http_key_hex"), Convert.ToHexStringLower(SsHmac.DeriveKey(v.S("key"), SsHmac.InfoHttp)), "http key");
        Assert.Equal(v.S("udp_key_hex"), Convert.ToHexStringLower(SsHmac.DeriveKey(v.S("key"), SsHmac.InfoUdp)), "udp key");
    }

    private static void CanonicalRequestAndHttpSignature()
    {
        var v = Vectors.Value;
        var canonical = SsHmac.CanonicalRequest(v.S("method"), v.S("path"), v.S("query"), v.S("host"), v.S("date"),
            v.S("nonce"), Encoding.UTF8.GetBytes(v.S("body")));
        Assert.Equal(v.S("canonical_request"), canonical, "canonical request");
        Assert.Equal(v.S("http_signature"), SsHmac.SignHttp(SsHmac.DeriveKey(v.S("key"), SsHmac.InfoHttp), canonical),
            "http signature");
        Assert.Equal(v.S("kid"), SsHmac.AuthorizationHeader(v.S("kid"), "x").Split("Credential=")[1].Split('/')[0], "credential");
    }

    private static void UdpSignature()
    {
        var v = Vectors.Value;
        var signature = SsHmac.SignUdp(SsHmac.DeriveKey(v.S("key"), SsHmac.InfoUdp), Encoding.UTF8.GetBytes(v.S("body")));
        Assert.Equal(v.S("udp_signature"), SsHmac.Base64Url(signature), "udp signature");
    }

    private static void QueryIsSortedAsRawStrings()
    {
        Assert.Equal("a=2&b=1&lat=50", SsHmac.CanonicalQuery("lat=50&b=1&a=2"));
        Assert.Equal("", SsHmac.CanonicalQuery(""));
        Assert.Equal("", SsHmac.CanonicalQuery(null));
    }

    private static void HttpsBody()
    {
        // The signing vector's body is the HTTPS layout of this position, byte for byte.
        var v = Vectors.Value;
        var p = new Position
        {
            Id = "OO-ABC", Latitude = 50.6943, Longitude = 4.3907, Altitude = 450, LastUpdate = 1763200000,
            GroundSpeed = 42, Course = 270, AircraftType = AircraftTypes.Motorplane,
        };
        var w = new JsonText();
        p.WriteJson(w);
        Assert.Equal(v.S("body"), w.ToString(), "body");
    }

    private static void TextAndBinaryDatagrams()
    {
        var v = Vectors.Value;
        var key = v.S("key");
        var udpKey = SsHmac.DeriveKey(key, SsHmac.InfoUdp);
        var count = 0;
        foreach (var d in v.GetProperty("udp_datagrams").EnumerateArray())
        {
            var name = d.S("name");
            var p = PositionOf(d.GetProperty("position"));
            var text = UdpCodec.TextPayload(p);
            var binary = UdpCodec.BinaryPayload(p);
            Assert.Equal(d.S("text_payload"), Encoding.ASCII.GetString(text), name + " text payload");
            Assert.Equal(d.S("text_signature"), SsHmac.Base64Url(SsHmac.SignUdp(udpKey, text)), name + " text signature");
            Assert.Equal(d.S("text_datagram"), Encoding.ASCII.GetString(UdpCodec.TextDatagram(key, p)), name + " text datagram");
            Assert.Equal(d.S("binary_payload_hex"), Convert.ToHexStringLower(binary), name + " binary payload");
            Assert.Equal(d.S("binary_signature_hex"), Convert.ToHexStringLower(SsHmac.SignUdp(udpKey, binary)),
                name + " binary signature");
            Assert.Equal(d.S("binary_datagram_hex"), Convert.ToHexStringLower(UdpCodec.BinaryDatagram(key, p)),
                name + " binary datagram");
            count++;
        }
        Assert.Equal(2, count, "datagram vectors");
    }

    private static void BinaryReplyDecodes()
    {
        var r = Vectors.Value.GetProperty("binary_reply");
        var reply = UdpCodec.DecodeReply(Convert.FromHexString(r.S("hex")));
        Assert.Equal(r.GetProperty("index").GetInt32(), reply.Index, "index");
        Assert.Equal(r.GetProperty("total").GetInt32(), reply.Total, "total");
        ItemsEqual(r.GetProperty("items"), reply.Items, "binary reply");
        var items = r.GetProperty("items").EnumerateArray().Select(ItemOf).ToList();
        Assert.Equal(r.S("hex"), Convert.ToHexStringLower(Replies.BinaryReply(1, 2, items)), "encoded reply");
    }

    private static void BinaryRefusalDecodes()
    {
        var r = Vectors.Value.GetProperty("binary_refusal");
        var refusal = UdpCodec.DecodeReply(Convert.FromHexString(r.S("hex"))).Refusal!;
        var expected = new Refusal(r.GetProperty("status").GetInt32(), r.S("reason"), r.S("field"), r.S("message"));
        Assert.Equal(expected, refusal, "refusal");
        Assert.Equal(r.S("hex"), Convert.ToHexStringLower(Replies.BinaryRefusal(expected)), "encoded refusal");
    }

    private static void TextReplyAndRefusalDecode()
    {
        var v = Vectors.Value;
        var reply = UdpCodec.DecodeReply(Encoding.UTF8.GetBytes(v.GetProperty("text_reply").S("datagram")));
        Assert.Equal((1, 2), (reply.Index, reply.Total), "index/total");
        ItemsEqual(v.GetProperty("text_reply").GetProperty("items"), reply.Items, "text reply");
        var refusal = UdpCodec.DecodeReply(Encoding.UTF8.GetBytes(v.GetProperty("text_refusal").S("datagram"))).Refusal!;
        Assert.Equal(("units", "altitude"), (refusal.Reason, refusal.Field), "reason/field");
        Assert.Equal(400, refusal.Status, "text refusal status");
        Assert.Equal("Altitude is in metres above mean sea level, between -500 and 15000.", refusal.Message, "message");
    }

    private static void AdvisoryRadiusDecodesInBothLayouts()
    {
        // An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1): the
        // advisory gets it, and the aircraft after it is read whole.
        var v = Vectors.Value;
        var b = v.GetProperty("binary_advisory_reply");
        var binary = UdpCodec.DecodeReply(Convert.FromHexString(b.S("hex")));
        Assert.Equal((b.GetProperty("index").GetInt32(), b.GetProperty("total").GetInt32()), (binary.Index, binary.Total),
            "index/total");
        var t = v.GetProperty("text_advisory_reply");
        var text = UdpCodec.DecodeReply(Encoding.UTF8.GetBytes(t.S("datagram")));
        foreach (var (name, items, reply) in new[] { ("binary", b.GetProperty("items"), binary), ("text", t.GetProperty("items"), text) })
        {
            ItemsEqual(items, reply.Items, name + " advisory reply");
            Assert.Equal(new Advisory(450, null, null), reply.Items[1].Advisory, name + ": the advisory's radius");
            Assert.True(reply.Items[1].IsAdvisory, name + ": the advisory");
            Assert.True(reply.Items[0].Advisory is null && reply.Items[2].Advisory is null, name + ": aircraft have no radius");
            Assert.Equal("OO-XYZ", reply.Items[2].CallSign, name + ": the item after the advisory is read whole");
            Assert.Equal(700, reply.Items[2].Distance, name + ": the last field of the item after the advisory");
        }
        var expected = b.GetProperty("items").EnumerateArray().Select(ItemOf).ToList();
        Assert.Equal(b.S("hex"), Convert.ToHexStringLower(Replies.BinaryReply(1, 1, expected)), "encoded reply");
        Assert.Equal(t.S("datagram").Split('\n', 2)[1], JsonSerializer.Serialize(expected.Select(Replies.TextRow).ToArray()),
            "encoded text rows");
    }

    private static void TypeCodesAreFrozen()
    {
        Assert.Equal(7, AircraftTypes.CodeOf("MOTORPLANE"));
        Assert.Equal(14, AircraftTypes.CodeOf("THREE_AXES_LIGHT_PLANE"));
        Assert.Equal(18, AircraftTypes.CodeOf("SLACKLINE"));
        Assert.Equal("UNKNOWN", AircraftTypes.NameOf(200));
        Assert.Equal(19, AircraftTypes.Codes.Count, "codes");
        Assert.Equal(16, AircraftTypes.Sendable.Count, "sendable");
    }

    private static void NumbersAreWrittenAsTheReference()
    {
        Assert.Equal("450", JsonText.FormatNumber(450.0));
        Assert.Equal("0", JsonText.FormatNumber(-0.0));
        Assert.Equal("-12.4", JsonText.FormatNumber(-12.4));
        Assert.Equal("50.6943", JsonText.FormatNumber(50.6943));
        Assert.Equal("1e-05", JsonText.FormatNumber(0.00001));
        Assert.Equal("0.0001", JsonText.FormatNumber(0.0001));
        Assert.Equal("10000000000000000", JsonText.FormatNumber(1e16));
        var w = new JsonText().BeginArray().String("a\"b\\cé\u007f\n").EndArray();
        Assert.Equal("[\"a\\\"b\\\\c\\u00e9\\u007f\\n\"]", w.ToString(), "escaping");
    }

    private static void RoundingIsHalfUp()
    {
        Assert.Equal(3L, UdpCodec.Round(2.5));
        Assert.Equal(-2L, UdpCodec.Round(-2.5));
        Assert.Equal(1L, UdpCodec.Round(0.5));
    }
}
