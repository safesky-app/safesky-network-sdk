using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.IO.Compression;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace SafeSky.Network.Tests;

/// <summary>One answer of the HTTP stand in: a status, headers, and a body built from the request's JSON.</summary>
public sealed record Answer(int Status, Dictionary<string, string> Headers, Func<JsonElement?, object> Body)
{
    public static Answer Json(int status, object body, Dictionary<string, string>? headers = null) =>
        new(status, headers ?? new Dictionary<string, string>(), _ => body);
}

/// <summary>What the HTTP stand in received.</summary>
public sealed record Seen(string Method, string Path, string Query, bool Gzip, JsonElement? Json, string Nonce,
    Dictionary<string, string> Headers);

/// <summary>Verifies SS-HMAC like the server, then answers from the scenario of the test.</summary>
public sealed class FakeApi : IDisposable
{
    private readonly HttpListener _listener = new();
    private readonly HashSet<string> _nonces = new();
    private readonly object _lock = new();

    public FakeApi(string key)
    {
        Key = key;
        var port = FreeTcpPort();
        BaseUrl = $"http://127.0.0.1:{port}";
        _listener.Prefixes.Add(BaseUrl + "/");
        _listener.Start();
        _ = Task.Run(LoopAsync);
    }

    public string Key { get; }
    public string BaseUrl { get; }

    /// <summary>Answered in turn; the last one repeats.</summary>
    public List<Answer> Scenario { get; set; } = [];

    public List<Seen> Seen { get; } = [];

    /// <summary>Gzip every answer (with Content-Encoding: gzip) when the request accepts it.</summary>
    public bool GzipAnswers { get; set; }

    public void Reset(params Answer[] scenario)
    {
        lock (_lock)
        {
            Seen.Clear();
            Scenario = scenario.ToList();
            GzipAnswers = false;
        }
    }

    public List<Seen> SeenSnapshot()
    {
        lock (_lock) return Seen.ToList();
    }

    private static int FreeTcpPort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        var port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    private async Task LoopAsync()
    {
        while (_listener.IsListening)
        {
            HttpListenerContext ctx;
            try
            {
                ctx = await _listener.GetContextAsync();
            }
            catch (Exception)
            {
                return;
            }
            _ = Task.Run(() => Handle(ctx));
        }
    }

    private void Handle(HttpListenerContext ctx)
    {
        var req = ctx.Request;
        using var ms = new MemoryStream();
        req.InputStream.CopyTo(ms);
        var body = ms.ToArray();
        var raw = req.RawUrl ?? "/";
        var q = raw.IndexOf('?');
        var path = q < 0 ? raw : raw[..q];
        var query = q < 0 ? "" : raw[(q + 1)..];
        var headers = req.Headers.AllKeys.Where(k => k is not null).ToDictionary(k => k!, k => req.Headers[k] ?? "",
            StringComparer.OrdinalIgnoreCase);
        string H(string name) => headers.TryGetValue(name, out var v) ? v : "";

        var canonical = SsHmac.CanonicalRequest(req.HttpMethod, path, query, H("Host"), H("X-SS-Date"), H("X-SS-Nonce"), body);
        var expected = SsHmac.SignHttp(SsHmac.DeriveKey(Key, SsHmac.InfoHttp), canonical);
        var gzip = H("Content-Encoding") == "gzip";
        var decoded = gzip ? Gunzip(body) : body;
        JsonElement? json = null;
        if (decoded.Length > 0)
        {
            using var doc = JsonDocument.Parse(decoded);
            json = doc.RootElement.Clone();
        }

        Answer answer;
        lock (_lock)
        {
            var ok = H("Authorization").Contains($"Signature={expected}")
                     && H("Authorization").Contains($"Credential={SsHmac.DeriveKid(Key)}/v1")
                     && H("X-SS-Alg") == "SS-HMAC-SHA256-V1"
                     && !_nonces.Contains(H("X-SS-Nonce"));
            _nonces.Add(H("X-SS-Nonce"));
            Seen.Add(new Seen(req.HttpMethod, path, query, gzip, json, H("X-SS-Nonce"), headers));
            answer = ok
                ? Scenario[Math.Min(Seen.Count - 1, Scenario.Count - 1)]
                : Answer.Json(401, new { reason = "signature", field = (string?)null, message = "bad signature" });
        }

        var data = JsonSerializer.SerializeToUtf8Bytes(answer.Body(json));
        var res = ctx.Response;
        res.StatusCode = answer.Status;
        foreach (var (name, value) in answer.Headers) res.AddHeader(name, value);
        res.ContentType = "application/json";
        if (GzipAnswers && H("Accept-Encoding").Contains("gzip"))
        {
            data = Gzip(data);
            res.AddHeader("Content-Encoding", "gzip");
        }
        res.ContentLength64 = data.Length;
        res.OutputStream.Write(data);
        res.Close();
    }

    internal static byte[] Gzip(byte[] data)
    {
        using var output = new MemoryStream();
        using (var gz = new GZipStream(output, CompressionMode.Compress, leaveOpen: true)) gz.Write(data);
        return output.ToArray();
    }

    internal static byte[] Gunzip(byte[] data)
    {
        using var input = new GZipStream(new MemoryStream(data), CompressionMode.Decompress);
        using var output = new MemoryStream();
        input.CopyTo(output);
        return output.ToArray();
    }

    public void Dispose()
    {
        _listener.Stop();
        _listener.Close();
    }
}

/// <summary>Verifies the UDP signature and replies with two datagrams, as the API cuts long replies.</summary>
public sealed class FakeUdp : IDisposable
{
    private readonly UdpClient _sock = new(new IPEndPoint(IPAddress.Loopback, 0));
    private readonly CancellationTokenSource _stop = new();

    public FakeUdp(string key, TrafficItem other)
    {
        Key = key;
        Other = other;
        Port = ((IPEndPoint)_sock.Client.LocalEndPoint!).Port;
        _ = Task.Run(LoopAsync);
    }

    public string Key { get; }
    public TrafficItem Other { get; }
    public int Port { get; }

    /// <summary>The advisory the second datagram carries in the <c>advisory</c> mode.</summary>
    public TrafficItem? Advisory { get; set; }

    /// <summary><c>reply</c>, <c>silent</c>, <c>refuse</c> or <c>advisory</c> (the second datagram carries an advisory
    /// among the items, as the API cuts a reply).</summary>
    public volatile string Mode = "reply";

    public ConcurrentQueue<byte[]> Received { get; } = new();

    public void Reset()
    {
        Mode = "reply";
        Received.Clear();
    }

    private async Task LoopAsync()
    {
        var udpKey = SsHmac.DeriveKey(Key, SsHmac.InfoUdp);
        while (!_stop.IsCancellationRequested)
        {
            UdpReceiveResult r;
            try
            {
                r = await _sock.ReceiveAsync(_stop.Token);
            }
            catch (Exception)
            {
                return;
            }
            var data = r.Buffer;
            Received.Enqueue(data);
            if (Mode == "silent") continue;
            if (data.AsSpan(0, 4).SequenceEqual("SSN2"u8))
            {
                var payload = data[36..];
                var signature = data[20..36];
                if (!SsHmac.SignUdp(udpKey, payload).AsSpan().SequenceEqual(signature)) continue;
                if (Mode == "refuse")
                {
                    await _sock.SendAsync(Replies.BinaryRefusal(new Refusal(422, "units", "altitude", "metres")), r.RemoteEndPoint);
                    continue;
                }
                foreach (var i in new[] { 1, 2 })
                {
                    var item = Mode == "advisory" && i == 2 && Advisory is not null ? Advisory : Other;
                    await _sock.SendAsync(Replies.BinaryReply(i, 2, [item]), r.RemoteEndPoint);
                }
            }
            else
            {
                var nl = Array.IndexOf(data, (byte)'\n');
                var head = Encoding.ASCII.GetString(data, 0, nl).Split(' ');
                var payload = data[(nl + 1)..];
                if (SsHmac.Base64Url(SsHmac.SignUdp(udpKey, payload)) != head[2]) continue;
                if (Mode == "refuse")
                {
                    await _sock.SendAsync(Encoding.ASCII.GetBytes(
                        "SSN1 ERR\n{\"reason\":\"units\",\"field\":\"altitude\",\"message\":\"metres\"}"), r.RemoteEndPoint);
                    continue;
                }
                var rows = Mode == "advisory" && Advisory is not null ? new[] { Other, Advisory } : new[] { Other };
                var body = JsonSerializer.Serialize(rows.Select(Replies.TextRow).ToArray());
                await _sock.SendAsync(Encoding.ASCII.GetBytes("SSN1 OK 1/1\n" + body), r.RemoteEndPoint);
            }
        }
    }

    public void Dispose()
    {
        _stop.Cancel();
        _sock.Dispose();
    }
}

/// <summary>The reply encoders of the server (<c>BinaryUdpCodec.encodeReply</c>), for the stand ins and the vectors.</summary>
public static class Replies
{
    public static byte[] BinaryReply(int index, int total, IReadOnlyList<TrafficItem> items)
    {
        var o = new List<byte>();
        o.AddRange("SSN2"u8.ToArray());
        o.AddRange(new[] { (byte)0x01, (byte)index, (byte)total, (byte)items.Count });
        foreach (var t in items)
        {
            var ident = Encoding.ASCII.GetBytes(t.Id).Take(20).ToArray();
            var callSign = t.CallSign is null ? null : Encoding.ASCII.GetBytes(t.CallSign).Take(16).ToArray();
            var transponder = t.TransponderType is null ? null : Encoding.ASCII.GetBytes(t.TransponderType).Take(12).ToArray();
            // An advisory's radius rides on flag 0x10, after the transponder type, capped at 65535 m.
            int? radius = t.IsAdvisory && t.Advisory is not null ? Math.Clamp(t.Advisory.Radius, 0, ushort.MaxValue) : null;
            var flags = (callSign is not null ? 0x01 : 0) | (t.VerticalRate is not null ? 0x02 : 0)
                        | (t.Distance is not null ? 0x04 : 0) | (transponder is not null ? 0x08 : 0)
                        | (radius is not null ? 0x10 : 0);
            o.Add((byte)ident.Length);
            o.AddRange(ident);
            var b = new byte[21];
            BinaryPrimitives.WriteInt32BigEndian(b, (int)Math.Floor(t.Latitude * 1e7 + 0.5));
            BinaryPrimitives.WriteInt32BigEndian(b.AsSpan(4), (int)Math.Floor(t.Longitude * 1e7 + 0.5));
            BinaryPrimitives.WriteInt16BigEndian(b.AsSpan(8), (short)(t.Altitude ?? 0));
            BinaryPrimitives.WriteUInt32BigEndian(b.AsSpan(10), (uint)(t.LastUpdate & 0xFFFFFFFF));
            BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(14), (ushort)((int)(t.GroundSpeed ?? 0) * 10));
            BinaryPrimitives.WriteUInt16BigEndian(b.AsSpan(16), (ushort)((int)(t.Course ?? 0) * 10));
            b[18] = (byte)AircraftTypes.CodeOf(t.AircraftType);
            b[19] = t.Status == AircraftStatus.Grounded ? (byte)0 : (byte)1;
            b[20] = (byte)flags;
            o.AddRange(b);
            if (t.VerticalRate is { } vr)
            {
                var v = new byte[2];
                BinaryPrimitives.WriteInt16BigEndian(v, (short)((int)vr * 10));
                o.AddRange(v);
            }
            if (t.Distance is { } d)
            {
                var v = new byte[4];
                BinaryPrimitives.WriteUInt32BigEndian(v, (uint)d);
                o.AddRange(v);
            }
            if (callSign is not null) { o.Add((byte)callSign.Length); o.AddRange(callSign); }
            if (transponder is not null) { o.Add((byte)transponder.Length); o.AddRange(transponder); }
            if (radius is { } r)
            {
                var v = new byte[2];
                BinaryPrimitives.WriteUInt16BigEndian(v, (ushort)r);
                o.AddRange(v);
            }
        }
        return o.ToArray();
    }

    /// <summary>The rows of a text reply (<c>TextUdpCodec.encodeReply</c>): thirteen elements, fourteen for an
    /// advisory with its radius.</summary>
    public static object?[] TextRow(TrafficItem t)
    {
        var row = new List<object?>
        {
            t.Id, t.Latitude, t.Longitude, t.Altitude, t.LastUpdate, t.GroundSpeed, t.Course,
            AircraftTypes.CodeOf(t.AircraftType), t.Status == AircraftStatus.Grounded ? "G" : "A", t.VerticalRate,
            t.CallSign, t.TransponderType, t.Distance,
        };
        if (t.IsAdvisory && t.Advisory is not null) row.Add(t.Advisory.Radius);
        return [.. row];
    }

    public static byte[] BinaryRefusal(Refusal r)
    {
        var reason = Encoding.ASCII.GetBytes(r.Reason);
        var field = Encoding.ASCII.GetBytes(r.Field ?? "");
        var message = Encoding.UTF8.GetBytes(r.Message).Take(300).ToArray();
        var o = new List<byte>();
        o.AddRange("SSN2"u8.ToArray());
        o.Add(0x02);
        o.Add((byte)(r.Status >> 8));
        o.Add((byte)r.Status);
        o.Add((byte)reason.Length);
        o.AddRange(reason);
        o.Add((byte)field.Length);
        o.AddRange(field);
        o.Add((byte)(message.Length >> 8));
        o.Add((byte)message.Length);
        o.AddRange(message);
        return o.ToArray();
    }
}
