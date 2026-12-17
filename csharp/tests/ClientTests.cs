using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace SafeSky.Network.Tests;

/// <summary>The client against local stand ins that verify signatures as the API does.</summary>
public sealed class ClientTests : IDisposable
{
    internal const string Key = "ssn_test_unittest0000000000000000000000000000000000";

    internal static readonly TrafficItem Other = new()
    {
        Id = "SN0123456789", Latitude = 50.7, Longitude = 4.4, Altitude = 600, LastUpdate = 1763200000,
        GroundSpeed = 30, Course = 90, AircraftType = "GLIDER", Status = "AIRBORNE", Distance = 1500,
    };

    private static readonly object OtherJson = new
    {
        id = Other.Id, latitude = Other.Latitude, longitude = Other.Longitude, altitude = Other.Altitude,
        last_update = Other.LastUpdate, ground_speed = 30, course = 90, aircraft_type = "GLIDER", status = "AIRBORNE",
        vertical_rate = (double?)null, call_sign = (string?)null, transponder_type = (string?)null, distance = 1500,
    };

    /// <summary>A drone operation announced in an area, as a UDP reply without its radius or an older server returns
    /// it: among the items, told apart by its transponder type, without the advisory object. Speed and course are 0, as the
    /// binary layout always carries them.</summary>
    internal static readonly TrafficItem Advisory = new()
    {
        Id = "SA7C1E2B9D40", Latitude = 50.843, Longitude = 4.355, Altitude = 120, LastUpdate = 1763200000,
        GroundSpeed = 0, Course = 0, AircraftType = "UAV", Status = "AIRBORNE", CallSign = "Bridge",
        TransponderType = "ADVISORY", Distance = 3100,
    };

    /// <summary>The same advisory as the API returns it over HTTPS (specification 4.9), with its advisory object
    /// unless <paramref name="withObject"/> is false.</summary>
    private static Dictionary<string, object?> AdvisoryJson(string transponderType = "ADVISORY", bool withObject = true)
    {
        var item = new Dictionary<string, object?>
        {
            ["id"] = Advisory.Id, ["latitude"] = Advisory.Latitude, ["longitude"] = Advisory.Longitude,
            ["altitude"] = Advisory.Altitude, ["last_update"] = Advisory.LastUpdate, ["ground_speed"] = 0, ["course"] = 0,
            ["aircraft_type"] = "UAV", ["status"] = "AIRBORNE", ["call_sign"] = Advisory.CallSign,
            ["transponder_type"] = transponderType, ["distance"] = Advisory.Distance,
        };
        if (withObject)
            item["advisory"] = new
            {
                radius = 450,
                remarks = "Inspection of the bridge, 2 drones",
                area = new
                {
                    type = "Polygon",
                    coordinates = new[] { new[] { new[] { 4.35, 50.84 }, new[] { 4.36, 50.84 }, new[] { 4.36, 50.85 }, new[] { 4.35, 50.84 } } },
                },
            };
        return item;
    }

    private readonly FakeApi _http = new(Key);
    private readonly FakeUdp _udp = new(Key, Other) { Advisory = Advisory };

    public void Dispose()
    {
        _http.Dispose();
        _udp.Dispose();
    }

    private static Position P(string id = "unit-1") => new()
    {
        Id = id, Latitude = 50.6943, Longitude = 4.3907, Altitude = 450, GroundSpeed = 42, Course = 270,
        AircraftType = AircraftTypes.Motorplane,
    };

    private SafeSkyNetworkClient NewClient(Action<SafeSkyNetworkClientOptions>? configure = null)
    {
        var options = new SafeSkyNetworkClientOptions
        {
            BaseUrl = _http.BaseUrl, UdpHost = "127.0.0.1", UdpPort = _udp.Port,
            UdpReplyTimeout = TimeSpan.FromSeconds(0.5), MinInterval = TimeSpan.FromSeconds(0.2),
        };
        configure?.Invoke(options);
        return new SafeSkyNetworkClient(Key, options);
    }

    /// <summary>Each test runs with a fresh scenario and a fresh client, as the reference's setUp does.</summary>
    public IEnumerable<(string, Func<Task>)> All()
    {
        (string, Func<Task>) T(string name, Func<SafeSkyNetworkClient, Task> test) => ("client: " + name, async () =>
        {
            _http.Reset(Answer.Json(200, new { accepted = true, traffic = new[] { OtherJson } }));
            _udp.Reset();
            await using var client = NewClient();
            await test(client);
        });

        return
        [
            T("key prefix picks the addresses", KeyPrefixPicksTheAddresses),
            T("HTTPS position is signed and returns traffic", HttpsPositionIsSignedAndReturnsTraffic),
            T("HTTPS headers", HttpsHeaders),
            T("HTTPS advisories come apart from the traffic", HttpsAdvisoriesComeApartFromTheTraffic),
            T("an older server mixing advisories into the traffic is split the same way", OlderServerMixingAdvisoriesIsSplit),
            T("a refusal raises with its reason and is not retried", ARefusalRaisesAndIsNotRetried),
            T("429 waits as asked then succeeds with a new nonce", RateLimitWaitsThenSucceeds),
            T("429 that persists raises rate limited", RateLimitThatPersistsRaises),
            T("503 is retried with backoff", GatewayErrorIsRetried),
            T("504 that persists raises a transport error", GatewayErrorThatPersistsRaises),
            T("no answer over HTTPS raises a transport error after the retries", NoAnswerRaisesTransportError),
            T("gzipped answers are decompressed", GzippedAnswersAreDecompressed),
            T("box query", BoxQuery),
            T("traffic query", TrafficQuery),
            T("own ids stay out of a traffic query", OwnIdsStayOutOfATrafficQuery),
            T("large batch is gzipped and split by 500", LargeBatchIsGzippedAndSplit),
            T("a small body is not gzipped", SmallBodyIsNotGzipped),
            T("UDP binary collects every reply datagram", UdpBinaryCollectsEveryReply),
            T("UDP reply with an advisory is split", UdpReplyWithAnAdvisoryIsSplit),
            T("UDP reply carries an advisory's radius in both layouts", UdpReplyCarriesTheAdvisoryRadius),
            T("UDP text layout", UdpTextLayout),
            T("UDP text refusal raises with status 400", UdpTextRefusalRaises),
            T("UDP silence is not an error", UdpSilenceIsNotAnError),
            T("UDP socket is reused after a silence", UdpSocketIsReusedAfterSilence),
            T("UDP refusal raises", UdpRefusalRaises),
            T("positions faster than the cadence are not sent", CadenceSkip),
            T("a fix that is not newer is not sent", OlderFixIsNotSent),
            T("types the API refuses are caught before sending", RefusedTypesAreCaught),
            T("invalid positions are caught before sending", InvalidPositionsAreCaught),
            T("cancellation is honoured", CancellationIsHonoured),
        ];
    }

    private static Task KeyPrefixPicksTheAddresses(SafeSkyNetworkClient _)
    {
        using var sandbox = new SafeSkyNetworkClient(Key);
        Assert.Equal("https://sandbox-api.safesky-network.com", sandbox.BaseUrl);
        Assert.Equal(("sandbox-udp.safesky-network.com", 52100), (sandbox.UdpHost, sandbox.UdpPort));
        using var live = new SafeSkyNetworkClient("ssn_live_x");
        Assert.Equal("https://api.safesky-network.com", live.BaseUrl);
        Assert.Equal(("udp.safesky-network.com", 52100), (live.UdpHost, live.UdpPort));
        Assert.Throws<ArgumentException>(() => new SafeSkyNetworkClient("sk_live_enterprise"));
        Assert.Throws<ArgumentException>(() => new SafeSkyNetworkClient(""));
        Assert.Equal(Transport.Udp, sandbox.Transport);
        Assert.Equal(UdpLayout.Binary, sandbox.UdpLayout);
        Assert.Equal(TimeSpan.FromSeconds(10), sandbox.Timeout);
        Assert.Equal(TimeSpan.FromSeconds(1.5), sandbox.UdpReplyTimeout);
        Assert.Equal(3, sandbox.MaxRetries);
        Assert.Equal(TimeSpan.FromSeconds(1), sandbox.MinInterval);
        return Task.CompletedTask;
    }

    private async Task HttpsPositionIsSignedAndReturnsTraffic(SafeSkyNetworkClient client)
    {
        var result = await client.SendPositionAsync(P(), Transport.Https, radius: 5000);
        Assert.Equal(true, result.Accepted);
        Assert.Equal(Transport.Https, result.Transport);
        Assert.Equal("SN0123456789", result.Traffic[0].Id);
        Assert.Equal(1500, result.Traffic[0].Distance);
        var seen = _http.SeenSnapshot();
        Assert.Equal(1, seen.Count, "requests");
        Assert.Equal("radius=5000", seen[0].Query);
        Assert.Equal("/v1/positions", seen[0].Path);
        var json = seen[0].Json!.Value;
        Assert.Equal("MOTORPLANE", json.GetProperty("aircraft_type").GetString());
        var lastUpdate = json.GetProperty("last_update");
        Assert.True(lastUpdate.ValueKind == JsonValueKind.Number && !lastUpdate.GetRawText().Contains('.'),
            "last_update is an integer");
    }

    private async Task HttpsHeaders(SafeSkyNetworkClient client)
    {
        await client.SendPositionAsync(P(), Transport.Https);
        var h = _http.SeenSnapshot()[0].Headers;
        Assert.True(Regex.IsMatch(h["Authorization"],
                "^SS-HMAC Credential=[A-Za-z0-9_-]{22}/v1, SignedHeaders=host;x-ss-date;x-ss-nonce, Signature=[A-Za-z0-9+/]{43}=$"),
            "Authorization: " + h["Authorization"]);
        Assert.True(Regex.IsMatch(h["X-SS-Date"], @"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$"), "X-SS-Date: " + h["X-SS-Date"]);
        Assert.True(Guid.TryParse(h["X-SS-Nonce"], out var nonce) && nonce.Version == 4, "X-SS-Nonce is a UUID v4");
        Assert.Equal("SS-HMAC-SHA256-V1", h["X-SS-Alg"]);
        Assert.Equal("safesky-network-csharp/0.3.0", h["User-Agent"]);
        Assert.True(h["Accept-Encoding"].Contains("gzip"), "Accept-Encoding: gzip");
        Assert.Equal("application/json", h["Content-Type"]);
    }

    private async Task ARefusalRaisesAndIsNotRetried(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(422, new { reason = "units", field = "altitude", message = "metres AMSL" }));
        var e = await Assert.ThrowsAsync<RefusedException>(() => client.SendPositionAsync(P(), Transport.Https));
        Assert.Equal(("units", 422, "altitude"), (e.Reason, e.Status, e.Field));
        Assert.Equal("metres AMSL", e.Refusal.Message);
        Assert.False(e is RateLimitedException, "not rate limited");
        Assert.Equal(1, _http.SeenSnapshot().Count, "requests");
    }

    private async Task RateLimitWaitsThenSucceeds(SafeSkyNetworkClient client)
    {
        _http.Reset(
            Answer.Json(429, new { reason = "rate", field = (string?)null, message = "slow down" },
                new Dictionary<string, string> { ["Retry-After"] = "1" }),
            Answer.Json(200, new { traffic = Array.Empty<object>(), limits = new { max_radius = 50000 } }));
        var started = Stopwatch.GetTimestamp();
        var result = await client.GetTrafficAsync(50.69, 4.39, 3000);
        Assert.True(Stopwatch.GetElapsedTime(started) >= TimeSpan.FromSeconds(1), "waited at least Retry-After");
        var seen = _http.SeenSnapshot();
        Assert.Equal(2, seen.Count, "requests");
        Assert.True(seen[0].Nonce != seen[1].Nonce, "a new nonce for the retry");
        Assert.Equal(50000, result.Limits["max_radius"].GetInt32());
    }

    private async Task RateLimitThatPersistsRaises(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(429, new { reason = "rate", field = (string?)null, message = "slow down" },
            new Dictionary<string, string> { ["Retry-After"] = "0" }));
        var e = await Assert.ThrowsAsync<RateLimitedException>(() => client.GetTrafficAsync(50.69, 4.39));
        Assert.Equal(client.MaxRetries + 1, _http.SeenSnapshot().Count, "requests");
        Assert.Equal(TimeSpan.Zero, e.RetryAfter);
        Assert.Equal(("rate", 429), (e.Reason, e.Status));
    }

    private async Task GatewayErrorIsRetried(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(503, new { reason = "unavailable", message = "later" }),
            Answer.Json(200, new { traffic = new[] { OtherJson }, limits = new { } }));
        var result = await client.GetTrafficAsync(50.69, 4.39);
        Assert.Equal(1, result.Traffic.Count, "traffic");
        Assert.Equal(2, _http.SeenSnapshot().Count, "requests");
    }

    private async Task GatewayErrorThatPersistsRaises(SafeSkyNetworkClient _)
    {
        _http.Reset(Answer.Json(504, new { }));
        await using var client = NewClient(o => o.MaxRetries = 1);
        var e = await Assert.ThrowsAsync<TransportException>(() => client.GetTrafficAsync(50.69, 4.39));
        Assert.Equal("GET /v1/traffic: 504 after 2 attempts", e.Message);
        Assert.Equal(2, _http.SeenSnapshot().Count, "requests");
    }

    private static async Task NoAnswerRaisesTransportError(SafeSkyNetworkClient _)
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        var port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop(); // nothing listens there any more
        await using var client = new SafeSkyNetworkClient(Key, new SafeSkyNetworkClientOptions
        {
            BaseUrl = $"http://127.0.0.1:{port}", MaxRetries = 1,
        });
        var started = Stopwatch.GetTimestamp();
        var e = await Assert.ThrowsAsync<TransportException>(() => client.GetTrafficAsync(50.69, 4.39));
        Assert.True(Stopwatch.GetElapsedTime(started) >= TimeSpan.FromSeconds(0.5), "waited a backoff before the retry");
        Assert.True(e.Message.StartsWith("GET /v1/traffic"), "message names the call: " + e.Message);
        await Assert.ThrowsAsync<TransportException>(() => client.HealthAsync());
    }

    private async Task GzippedAnswersAreDecompressed(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(200, new { traffic = Enumerable.Repeat(OtherJson, 20).ToArray(), limits = new { } }));
        _http.GzipAnswers = true;
        var result = await client.GetTrafficAsync(50.69, 4.39);
        Assert.Equal(20, result.Traffic.Count, "traffic");
    }

    private async Task BoxQuery(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(200, new { traffic = Array.Empty<object>(), limits = new { } }));
        var result = await client.GetTrafficInBoxAsync(50.6, 4.3, 50.9, 4.6);
        Assert.Equal("bbox=4.3,50.6,4.6,50.9", _http.SeenSnapshot()[0].Query);
        Assert.Equal(0, result.Traffic.Count, "traffic");
    }

    private async Task TrafficQuery(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(200, new { traffic = Array.Empty<object>(), limits = new { } }));
        await client.GetTrafficAsync(50.69, -4.39, 3000, altitudeMin: 0, altitudeMax: 2000);
        var seen = _http.SeenSnapshot()[0];
        Assert.Equal(("GET", "/v1/traffic"), (seen.Method, seen.Path));
        Assert.Equal("lat=50.69&lng=-4.39&radius=3000&altitude_min=0&altitude_max=2000", seen.Query);
    }

    private async Task OwnIdsStayOutOfATrafficQuery(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(200, new { traffic = Array.Empty<object>(), limits = new { } }));
        await client.GetTrafficAsync(50.69, 4.39, 3000, ids: ["OO-ABC"]);
        Assert.Equal("lat=50.69&lng=4.39&radius=3000&id=OO-ABC", _http.SeenSnapshot()[0].Query);
        await client.GetTrafficInBoxAsync(50.6, 4.3, 50.9, 4.6, ids: ["OO-ABC", "OO-DEF"]);
        Assert.Equal("bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF", _http.SeenSnapshot()[1].Query);
        var tooMany = Enumerable.Range(0, 51).Select(i => $"A{i}").ToList();
        await Assert.ThrowsAsync<ArgumentException>(() => client.GetTrafficAsync(50.69, 4.39, ids: tooMany), "51 ids");
        await Assert.ThrowsAsync<ArgumentException>(() => client.GetTrafficAsync(50.69, 4.39, ids: ["has,comma"]), "comma");
        Assert.Equal(2, _http.SeenSnapshot().Count, "requests sent");
    }

    private async Task LargeBatchIsGzippedAndSplit(SafeSkyNetworkClient client)
    {
        _http.Reset(new Answer(200, new Dictionary<string, string>(), body => new
        {
            accepted = true,
            accepted_count = body!.Value.GetArrayLength() - 1,
            refused = new[]
            {
                new { index = 0, id = body.Value[0].GetProperty("id").GetString(), reason = "cadence", field = (string?)null, message = "" },
            },
        }));
        var positions = Enumerable.Range(0, 620).Select(i => P($"fleet-{i}")).ToList();
        var result = await client.SendPositionsAsync(positions);
        var seen = _http.SeenSnapshot();
        Assert.SequenceEqual([500, 120], seen.Select(s => s.Json!.Value.GetArrayLength()), "batch sizes");
        Assert.True(seen.All(s => s.Gzip), "every batch gzipped");
        Assert.Equal(618, result.AcceptedCount);
        Assert.SequenceEqual([0, 500], result.Refused.Select(r => r.Index), "rebased indexes");
        Assert.SequenceEqual(["fleet-0", "fleet-500"], result.Refused.Select(r => r.Id!), "refused ids");
        Assert.Equal("cadence", result.Refused[0].Reason);
    }

    private async Task SmallBodyIsNotGzipped(SafeSkyNetworkClient client)
    {
        _http.Reset(Answer.Json(200, new { accepted = true, accepted_count = 2, refused = Array.Empty<object>() }));
        var result = await client.SendPositionsAsync([P("a-1"), P("a-2")]);
        Assert.Equal(2, result.AcceptedCount);
        Assert.False(_http.SeenSnapshot()[0].Gzip, "gzipped");
    }

    private async Task UdpBinaryCollectsEveryReply(SafeSkyNetworkClient client)
    {
        var result = await client.SendPositionAsync(P());
        Assert.Equal(true, result.Accepted);
        Assert.Equal(Transport.Udp, result.Transport);
        Assert.Equal(2, result.Traffic.Count, "traffic");
        Assert.True(_udp.Received.TryPeek(out var first) && first.AsSpan(0, 4).SequenceEqual("SSN2"u8), "SSN2 datagram");
        Assert.Equal(1500, result.Traffic[0].Distance);
        Assert.Equal(Other, result.Traffic[0], "decoded item");
    }

    private async Task HttpsAdvisoriesComeApartFromTheTraffic(SafeSkyNetworkClient client)
    {
        _http.Reset(
            Answer.Json(200, new { accepted = true, traffic = new[] { OtherJson }, advisories = new[] { AdvisoryJson() } }),
            Answer.Json(200, new { traffic = new[] { OtherJson }, advisories = new[] { AdvisoryJson() }, limits = new { radius = 20000 } }));
        var result = await client.SendPositionAsync(P(), Transport.Https);
        Assert.Equal(1, result.Traffic.Count, "traffic");
        Assert.Equal(Other, result.Traffic[0], "aircraft");
        Assert.Equal(1, result.Advisories.Count, "advisories");
        var item = result.Advisories[0];
        Assert.Equal("SA7C1E2B9D40", item.Id);
        Assert.True(item.IsAdvisory, "IsAdvisory");
        Assert.Equal(120, item.Altitude);
        Assert.Equal("Bridge", item.CallSign);
        Assert.Equal(3100, item.Distance);
        Assert.True(item.Advisory is not null, "advisory object");
        Assert.Equal(450, item.Advisory!.Radius);
        Assert.Equal("Inspection of the bridge, 2 drones", item.Advisory.Remarks);
        Assert.Equal("Polygon", item.Advisory.Area!.Value.GetProperty("type").GetString());
        Assert.Equal(4, item.Advisory.Area.Value.GetProperty("coordinates")[0].GetArrayLength(), "polygon vertices");
        Assert.True(result.Traffic[0].Advisory is null, "an aircraft has no advisory object");
        var traffic = await client.GetTrafficAsync(50.69, 4.39, 3000);
        Assert.Equal(1, traffic.Traffic.Count, "traffic query: aircraft");
        Assert.Equal(1, traffic.Advisories.Count, "traffic query: advisories");
        Assert.Equal(450, traffic.Advisories[0].Advisory!.Radius);
        Assert.Equal(20000, traffic.Limits["radius"].GetInt32());
    }

    private async Task OlderServerMixingAdvisoriesIsSplit(SafeSkyNetworkClient client)
    {
        _http.Reset(
            Answer.Json(200, new { accepted = true, traffic = new object[] { OtherJson, AdvisoryJson("Advisory", withObject: false) } }),
            Answer.Json(200, new { traffic = new object[] { AdvisoryJson(withObject: false), OtherJson }, limits = new { } }));
        var result = await client.SendPositionAsync(P(), Transport.Https);
        Assert.Equal(1, result.Traffic.Count, "traffic");
        Assert.Equal(Other, result.Traffic[0], "aircraft");
        Assert.Equal(1, result.Advisories.Count, "advisories");
        Assert.Equal("SA7C1E2B9D40", result.Advisories[0].Id);
        Assert.True(result.Advisories[0].IsAdvisory, "told apart whatever the case");
        Assert.True(result.Advisories[0].Advisory is null, "no advisory object from an older server");
        // A position skipped by the cadence repeats the last traffic and the last advisories.
        var again = await client.SendPositionAsync(P(), Transport.Https);
        Assert.True(again.Skipped, "skipped");
        Assert.Equal(1, again.Traffic.Count, "skipped: traffic");
        Assert.Equal(1, again.Advisories.Count, "skipped: advisories");
        Assert.Equal("SA7C1E2B9D40", again.Advisories[0].Id);
        var traffic = await client.GetTrafficAsync(50.69, 4.39, 3000);
        Assert.Equal(1, traffic.Traffic.Count, "traffic query: aircraft");
        Assert.Equal(Other, traffic.Traffic[0], "traffic query: the aircraft");
        Assert.Equal(1, traffic.Advisories.Count, "traffic query: advisories");
        Assert.Equal(2, _http.SeenSnapshot().Count, "the skipped position is not sent");
    }

    private async Task UdpReplyWithAnAdvisoryIsSplit(SafeSkyNetworkClient client)
    {
        _udp.Mode = "advisory";
        var result = await client.SendPositionAsync(P());
        Assert.Equal(true, result.Accepted);
        Assert.Equal(Transport.Udp, result.Transport);
        Assert.Equal(1, result.Traffic.Count, "traffic");
        Assert.Equal(Other, result.Traffic[0], "aircraft");
        Assert.Equal(1, result.Advisories.Count, "advisories");
        Assert.Equal(Advisory, result.Advisories[0], "the advisory, without an advisory object");
        Assert.True(result.Advisories[0].Advisory is null, "no advisory object when the reply carries no radius");
        _udp.Mode = "silent";
        var quiet = await client.SendPositionAsync(P("quiet-1"));
        Assert.Equal(0, quiet.Advisories.Count, "an unanswered send has an empty advisories list");
    }

    private async Task UdpReplyCarriesTheAdvisoryRadius(SafeSkyNetworkClient client)
    {
        // A server that puts the radius in the reply (flag 0x10 in SSN2, a fourteenth element in SSN1): the advisory
        // gets an advisory object with the radius only, and the aircraft keep none.
        var withRadius = Advisory with { Advisory = new global::SafeSky.Network.Advisory(450, null, null) };
        _udp.Advisory = withRadius;
        _udp.Mode = "advisory";
        try
        {
            var binary = await client.SendPositionAsync(P("radius-1"));
            Assert.Equal(withRadius, binary.Advisories.Single(), "binary: the advisory with its radius");
            Assert.Equal(Other, binary.Traffic.Single(), "binary: the aircraft");
            await using var textClient = NewClient(o => o.UdpLayout = UdpLayout.Text);
            var text = await textClient.SendPositionAsync(P("radius-2"));
            Assert.Equal(withRadius, text.Advisories.Single(), "text: the advisory with its radius");
            Assert.Equal(Other, text.Traffic.Single(), "text: the aircraft");
            Assert.Equal(450, text.Advisories[0].Advisory!.Radius);
            Assert.True(text.Advisories[0].Advisory!.Remarks is null && text.Advisories[0].Advisory!.Area is null,
                "no remarks, no area over UDP");
        }
        finally
        {
            _udp.Advisory = Advisory;
        }
    }

    private async Task UdpTextLayout(SafeSkyNetworkClient _)
    {
        await using var client = NewClient(o => o.UdpLayout = UdpLayout.Text);
        var result = await client.SendPositionAsync(P("text-1"));
        Assert.Equal(true, result.Accepted);
        Assert.Equal("GLIDER", result.Traffic[0].AircraftType);
        Assert.Equal(1500, result.Traffic[0].Distance);
        Assert.True(_udp.Received.TryPeek(out var first) && first.AsSpan(0, 5).SequenceEqual("SSN1 "u8), "SSN1 datagram");
    }

    private async Task UdpTextRefusalRaises(SafeSkyNetworkClient _)
    {
        _udp.Mode = "refuse";
        await using var client = NewClient(o => o.UdpLayout = UdpLayout.Text);
        var e = await Assert.ThrowsAsync<RefusedException>(() => client.SendPositionAsync(P("text-2")));
        Assert.Equal(("units", 400, "altitude"), (e.Reason, e.Status, e.Field));
    }

    private async Task UdpSilenceIsNotAnError(SafeSkyNetworkClient client)
    {
        _udp.Mode = "silent";
        var result = await client.SendPositionAsync(P("quiet-1"));
        Assert.Equal(null, result.Accepted);
        Assert.Equal(0, result.Traffic.Count, "traffic");
        Assert.False(result.Skipped, "skipped");
    }

    private async Task UdpSocketIsReusedAfterSilence(SafeSkyNetworkClient client)
    {
        _udp.Mode = "silent";
        Assert.Equal(null, (await client.SendPositionAsync(P("quiet-2"))).Accepted);
        _udp.Mode = "reply";
        var result = await client.SendPositionAsync(P("loud-2"));
        Assert.Equal(true, result.Accepted);
        Assert.Equal(2, result.Traffic.Count, "traffic");
    }

    private async Task UdpRefusalRaises(SafeSkyNetworkClient client)
    {
        _udp.Mode = "refuse";
        var e = await Assert.ThrowsAsync<RefusedException>(() => client.SendPositionAsync(P("refused-1")));
        Assert.Equal(("units", 422, "altitude"), (e.Reason, e.Status, e.Field));
    }

    private async Task CadenceSkip(SafeSkyNetworkClient client)
    {
        var first = await client.SendPositionAsync(P("fast-1"));
        var second = await client.SendPositionAsync(P("fast-1"));
        Assert.False(first.Skipped, "first skipped");
        Assert.True(second.Skipped, "second skipped");
        Assert.Equal(null, second.Accepted);
        Assert.True(ReferenceEquals(first.Traffic, second.Traffic) || first.Traffic.SequenceEqual(second.Traffic),
            "the last traffic is repeated");
        Assert.Equal(1, _udp.Received.Count, "datagrams sent");
        await Task.Delay(1050); // last_update must move on by a second as well
        Assert.False((await client.SendPositionAsync(P("fast-1"))).Skipped, "third skipped");
        Assert.Equal(2, _udp.Received.Count, "datagrams sent");
    }

    private async Task OlderFixIsNotSent(SafeSkyNetworkClient client)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        await client.SendPositionAsync(P("old-1") with { LastUpdate = now });
        await Task.Delay(300); // past the minimum interval of the test client
        Assert.True((await client.SendPositionAsync(P("old-1") with { LastUpdate = now })).Skipped, "same fix skipped");
        Assert.False((await client.SendPositionAsync(P("old-1") with { LastUpdate = now + 1 })).Skipped, "newer fix sent");
        Assert.Equal(2, _udp.Received.Count, "datagrams sent");
    }

    private async Task RefusedTypesAreCaught(SafeSkyNetworkClient client)
    {
        (P("drone-1") with { AircraftType = "UAV" }).Validate(); // a drone sends its position like any other aircraft
        foreach (var kind in new[] { "MILITARY", "STATIC_OBJECT", "SLACKLINE", "SPACESHIP" })
            await Assert.ThrowsAsync<ArgumentException>(() => client.SendPositionAsync(P() with { AircraftType = kind }), kind);
        Assert.Equal(0, _udp.Received.Count, "datagrams sent");
    }

    private async Task InvalidPositionsAreCaught(SafeSkyNetworkClient client)
    {
        Position[] invalid =
        [
            P(""), P("has space"), P("abcdefghijklmnopqrstu"), P("caf\u00e9"), P() with { Latitude = 90.1 },
            P() with { Longitude = -180.5 }, P() with { Latitude = double.NaN }, P() with { Status = "TAXIING" },
            P() with { RfIds = ["A", "B", "C", "D"] }, P() with { CallSign = "\u00c9COLE" },
        ];
        foreach (var p in invalid)
            await Assert.ThrowsAsync<ArgumentException>(() => client.SendPositionAsync(p), p.ToString());
        await Assert.ThrowsAsync<ArgumentException>(() => client.SendPositionsAsync([P("ok-1"), P("bad id")]), "batch");
        Assert.Equal(0, _udp.Received.Count, "datagrams sent");
        Assert.Equal(0, _http.SeenSnapshot().Count, "requests");
        // Twenty characters and every printable ASCII character but the space are fine.
        P("abcdefghijklmnopqrst").Validate();
        P("!~#$%&'()*+,-./:;<=>").Validate();
        (P() with { Status = AircraftStatus.Grounded, RfIds = ["4B1A2C", "DD1234", "X"], CallSign = "OO-ABC" }).Validate();
    }

    private async Task CancellationIsHonoured(SafeSkyNetworkClient client)
    {
        _udp.Mode = "silent";
        using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(100));
        var started = Stopwatch.GetTimestamp();
        await Assert.ThrowsAsync<OperationCanceledException>(() => client.SendPositionAsync(P("cancel-1"),
            cancellationToken: cts.Token));
        Assert.True(Stopwatch.GetElapsedTime(started) < TimeSpan.FromSeconds(0.45), "stopped before the reply timeout");
    }
}
