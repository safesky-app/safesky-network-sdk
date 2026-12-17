using System.Diagnostics;
using System.Globalization;
using System.IO.Compression;
using System.Net;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Text;
using System.Text.Json;

namespace SafeSky.Network;

/// <summary>
/// A client of the SafeSky Network API (API specification 4.7 and 4.8) for one API key.
/// <para>Two calls cover most integrations: <see cref="SendPositionAsync"/> sends the position of one aircraft and
/// returns the traffic around it, over UDP (binary by default) or HTTPS; <see cref="GetTrafficAsync"/> returns the
/// traffic around a point, over HTTPS.</para>
/// <para>Signing, retries, waiting when the API asks for it, reassembly of UDP replies, the one second cadence per
/// aircraft and the supervision of the UDP link in flight are handled here, so an integration built on this client
/// behaves as the technical check expects and keeps working on an unstable cellular link. One client is safe to use
/// from several tasks at once; UDP sends go one at a time, and a newer position of an aircraft replaces one still
/// waiting.</para>
/// </summary>
public sealed class SafeSkyNetworkClient : IDisposable, IAsyncDisposable
{
    /// <summary>The version of this library.</summary>
    public const string Version = "0.3.0";

    internal const int MaxBatch = 500;

    /// <summary>The most ids one traffic query may leave out (<c>GET /v1/traffic</c>, <c>id</c>).</summary>
    public const int MaxTrafficIds = 50;
    internal const int GzipAboveBytes = 1024;
    internal const string UserAgent = "safesky-network-csharp/" + Version;

    private readonly byte[] _httpKey;
    private readonly byte[] _udpKey;
    private readonly byte[] _kidBytes;
    private readonly Uri _baseUri;
    private readonly HttpClient _http;
    private readonly Action<string>? _log;
    private readonly SemaphoreSlim _udpLock = new(1, 1);
    private readonly object _cadenceLock = new();
    private readonly Dictionary<string, (TimeSpan SentAt, long LastUpdate, IReadOnlyList<TrafficItem> Traffic,
        IReadOnlyList<TrafficItem> Advisories)> _lastSent = new();
    private readonly LinkSupervisor _link;
    private readonly object _waitingLock = new();
    private readonly Dictionary<string, long> _waiting = new();
    private readonly long _startedAt = Stopwatch.GetTimestamp();
    private long _tickets;
    private IUdpTransport? _udp;
    private volatile LinkObserver _observer = new();
    private bool _disposed;

    // Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
    private Func<TimeSpan> _clock;
    private Func<string, int, IUdpTransport> _transportFactory = (host, port) => new DatagramTransport(host, port);
    private Func<TimeSpan, TimeSpan> _jitter = upTo => TimeSpan.FromTicks((long)(Random.Shared.NextDouble() * upTo.Ticks));

    /// <summary>A client for one API key.</summary>
    /// <param name="apiKey">The key from the SafeSky Network Developer Portal, <c>ssn_test_</c> (sandbox) or <c>ssn_live_</c>
    /// (live Network). The prefix picks the addresses.</param>
    /// <param name="options">The options; every one has a default.</param>
    /// <exception cref="ArgumentException">The key is not a SafeSky Network API key, or an option is invalid.</exception>
    public SafeSkyNetworkClient(string apiKey, SafeSkyNetworkClientOptions? options = null)
    {
        if (string.IsNullOrEmpty(apiKey) || !(apiKey.StartsWith("ssn_test_", StringComparison.Ordinal)
                                              || apiKey.StartsWith("ssn_live_", StringComparison.Ordinal)))
            throw new ArgumentException("api_key: a SafeSky Network API key starts with ssn_test_ or ssn_live_",
                nameof(apiKey));
        options ??= new SafeSkyNetworkClientOptions();
        if (options.MaxRetries < 0) throw new ArgumentException("MaxRetries: 0 or more", nameof(options));
        var addresses = apiKey.StartsWith("ssn_test_", StringComparison.Ordinal)
            ? NetworkAddress.Sandbox
            : NetworkAddress.Production;
        Kid = SsHmac.DeriveKid(apiKey);
        _kidBytes = SsHmac.KidBytes(apiKey);
        _httpKey = SsHmac.DeriveKey(apiKey, SsHmac.InfoHttp);
        _udpKey = SsHmac.DeriveKey(apiKey, SsHmac.InfoUdp);
        BaseUrl = (options.BaseUrl ?? addresses.BaseUrl).TrimEnd('/');
        if (!Uri.TryCreate(BaseUrl, UriKind.Absolute, out var baseUri) || (baseUri.Scheme != "https" && baseUri.Scheme != "http"))
            throw new ArgumentException("BaseUrl: an absolute http or https address", nameof(options));
        _baseUri = baseUri;
        UdpHost = options.UdpHost ?? addresses.UdpHost;
        UdpPort = options.UdpPort ?? addresses.UdpPort;
        Transport = options.Transport;
        UdpLayout = options.UdpLayout;
        Timeout = options.Timeout;
        UdpReplyTimeout = options.UdpReplyTimeout;
        MaxRetries = options.MaxRetries;
        MinInterval = options.MinInterval;
        LinkSupervision = options.LinkSupervision ?? new LinkSupervisionOptions();
        LinkSupervision.Validate();
        _link = new LinkSupervisor(LinkSupervision);
        _clock = () => Stopwatch.GetElapsedTime(_startedAt);
        _log = options.Log;
        _http = new HttpClient(new SocketsHttpHandler
        {
            AutomaticDecompression = DecompressionMethods.GZip,
            PooledConnectionLifetime = TimeSpan.FromMinutes(5),
        })
        {
            Timeout = System.Threading.Timeout.InfiniteTimeSpan, // each attempt has its own timeout
        };
    }

    /// <summary>The key identifier sent with every message (the key itself never travels).</summary>
    public string Kid { get; }

    /// <summary>The HTTPS address in use.</summary>
    public string BaseUrl { get; }

    /// <summary>The UDP host in use.</summary>
    public string UdpHost { get; }

    /// <summary>The UDP port in use.</summary>
    public int UdpPort { get; }

    /// <summary>The default transport of <see cref="SendPositionAsync"/>.</summary>
    public Transport Transport { get; }

    /// <summary>The UDP layout in use.</summary>
    public UdpLayout UdpLayout { get; }

    /// <summary>How long to wait for an HTTPS answer.</summary>
    public TimeSpan Timeout { get; }

    /// <summary>How long to wait for the UDP replies.</summary>
    public TimeSpan UdpReplyTimeout { get; }

    /// <summary>Retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error.</summary>
    public int MaxRetries { get; }

    /// <summary>Time between two positions of the same aircraft.</summary>
    public TimeSpan MinInterval { get; }

    /// <summary>The parameters of link supervision (specification 4.8).</summary>
    public LinkSupervisionOptions LinkSupervision { get; }

    /// <summary>The UDP link as the client sees it from the replies of the API (specification 4.8).</summary>
    public LinkStatus LinkStatus => _link.Status(_clock());

    // ------------------------------------------------------------ the link

    /// <summary>Registers what the app wants to hear: every change of <see cref="LinkState"/>, and the rate limited
    /// offline warnings. Replaces the previous observer.</summary>
    public void SetLinkObserver(LinkObserver observer)
    {
        ArgumentNullException.ThrowIfNull(observer);
        _observer = observer;
    }

    /// <summary>Tells the client that the network changed (a new interface, a new address): the next send rebinds
    /// the socket first, whatever the backoff. Ignored during the startup grace. Every call counts; when your
    /// platform tells which network it reports, prefer <see cref="NotifyNetworkChanged(string?)"/>.</summary>
    public void NotifyNetworkChanged() => _link.NoteNetworkChanged(_clock(), null);

    /// <summary>Tells the client that the network changed, with the identity of the network your platform reported
    /// (its handle, its name or its transport, for example <c>"100:cellular"</c>): the same network reported again
    /// is ignored, so a platform that repeats its signal never rebinds a working socket. The identity is recorded
    /// even during the startup grace. A null <paramref name="network"/> counts every call, as
    /// <see cref="NotifyNetworkChanged()"/> does.</summary>
    public void NotifyNetworkChanged(string? network) => _link.NoteNetworkChanged(_clock(), network);

    /// <summary>The shared link scenarios inject the clock, the transport and the jitter here. Tests only.</summary>
    internal void UseTestHooks(Func<TimeSpan> clock, Func<string, int, IUdpTransport> transportFactory,
        Func<TimeSpan, TimeSpan> jitter)
    {
        _clock = clock;
        _transportFactory = transportFactory;
        _jitter = jitter;
    }

    // ------------------------------------------------------------ public calls

    /// <summary>
    /// Sends one position and returns the traffic around it.
    /// Over UDP, no answer is not an error: <see cref="SendResult.Accepted"/> is then null,
    /// <see cref="SendResult.Link"/> says how the link is doing, and the next position simply follows. A refusal
    /// raises <see cref="RefusedException"/>. <paramref name="radius"/> and <paramref name="altitudeDelta"/> (metres)
    /// tune the traffic returned over HTTPS.
    /// </summary>
    /// <exception cref="ArgumentException">The position cannot be sent (checked before sending).</exception>
    /// <exception cref="RefusedException">The API refused the position.</exception>
    /// <exception cref="RateLimitedException">Still limited after waiting as asked (HTTPS).</exception>
    /// <exception cref="TransportException">The API could not be reached (HTTPS, after the retries), or the UDP
    /// socket failed for a reason that is not a network condition.</exception>
    public async Task<SendResult> SendPositionAsync(Position position, Transport? transport = null, int? radius = null,
        int? altitudeDelta = null, CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(position);
        ObjectDisposedException.ThrowIf(_disposed, this);
        position = position.Stamped();
        position.Validate();
        var via = transport ?? Transport;
        var skipped = Skip(position);
        if (skipped is { } last)
            return new SendResult(null, last.Traffic, last.Advisories, via, true, via == Transport.Udp ? LinkStatus : null);
        SendResult result;
        if (via == Transport.Udp)
        {
            result = await SendUdpAsync(position, cancellationToken).ConfigureAwait(false);
        }
        else
        {
            var query = Query(("radius", Int(radius)), ("altitude_delta", Int(altitudeDelta)));
            using var answer = await RequestAsync("POST", "/v1/positions", query, JsonOf(position.WriteJson),
                cancellationToken).ConfigureAwait(false);
            var root = answer.RootElement;
            var (traffic, advisories) = TrafficOf(root);
            result = new SendResult(
                root.TryGetProperty("accepted", out var a) && a.ValueKind == JsonValueKind.True,
                traffic, advisories, Transport.Https, false);
        }
        if (!result.Skipped)
        {
            lock (_cadenceLock)
                _lastSent[position.Id] = (_clock(), position.LastUpdate!.Value, result.Traffic, result.Advisories);
        }
        return result;
    }

    /// <summary>
    /// Sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most 500. One refused
    /// position never fails the others: it is listed in <see cref="BatchResult.Refused"/> with its index in
    /// <paramref name="positions"/>.
    /// </summary>
    /// <exception cref="ArgumentException">A position cannot be sent (checked before sending anything).</exception>
    public async Task<BatchResult> SendPositionsAsync(IEnumerable<Position> positions,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(positions);
        ObjectDisposedException.ThrowIf(_disposed, this);
        var stamped = positions.Select(p => p.Stamped()).ToList();
        foreach (var p in stamped) p.Validate();
        var accepted = 0;
        var refused = new List<RefusedPosition>();
        for (var start = 0; start < stamped.Count; start += MaxBatch)
        {
            var chunk = stamped.Skip(start).Take(MaxBatch).ToList();
            var body = JsonOf(w =>
            {
                w.BeginArray();
                foreach (var p in chunk) p.WriteJson(w);
                w.EndArray();
            });
            using var answer = await RequestAsync("POST", "/v1/positions", "", body, cancellationToken)
                .ConfigureAwait(false);
            var root = answer.RootElement;
            accepted += (int)(Json.OptLong(root, "accepted_count") ?? 0);
            if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty("refused", out var list)
                                                       && list.ValueKind == JsonValueKind.Array)
            {
                foreach (var r in list.EnumerateArray())
                    refused.Add(new RefusedPosition(start + (int)(Json.OptLong(r, "index") ?? 0), Json.OptString(r, "id"),
                        Json.OptString(r, "reason") ?? "", Json.OptString(r, "field"), Json.OptString(r, "message") ?? ""));
            }
        }
        return new BatchResult(accepted, refused);
    }

    /// <summary>The traffic around a point, <paramref name="radius"/> in metres (the API applies its default and
    /// maximum), over HTTPS. <paramref name="ids"/> are the ids you publish your own aircraft under (one for an app,
    /// several for a batch, <see cref="MaxTrafficIds"/> at most): they stay out of the answer, as in the reply to a
    /// position.</summary>
    /// <exception cref="ArgumentException">Too many ids, or an id the API would refuse.</exception>
    public Task<TrafficResult> GetTrafficAsync(double latitude, double longitude, int? radius = null,
        int? altitudeMin = null, int? altitudeMax = null, IReadOnlyList<string>? ids = null,
        CancellationToken cancellationToken = default) =>
        TrafficAsync(Query(("lat", Num(latitude)), ("lng", Num(longitude)), ("radius", Int(radius)),
            ("altitude_min", Int(altitudeMin)), ("altitude_max", Int(altitudeMax)), ("id", Ids(ids))), cancellationToken);

    /// <summary>The traffic in a bounding box (of any size), over HTTPS; <paramref name="ids"/> as
    /// in <see cref="GetTrafficAsync"/>.</summary>
    /// <exception cref="ArgumentException">Too many ids, or an id the API would refuse.</exception>
    public Task<TrafficResult> GetTrafficInBoxAsync(double minLatitude, double minLongitude, double maxLatitude,
        double maxLongitude, int? altitudeMin = null, int? altitudeMax = null, IReadOnlyList<string>? ids = null,
        CancellationToken cancellationToken = default)
    {
        var bbox = $"{Num(minLongitude)},{Num(minLatitude)},{Num(maxLongitude)},{Num(maxLatitude)}";
        return TrafficAsync(Query(("bbox", bbox), ("altitude_min", Int(altitudeMin)), ("altitude_max", Int(altitudeMax)),
            ("id", Ids(ids))), cancellationToken);
    }

    /// <summary>The API's public health answer. Needs no signature.</summary>
    /// <exception cref="TransportException">The API could not be reached or did not answer 200.</exception>
    public async Task<JsonElement> HealthAsync(CancellationToken cancellationToken = default)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        const string what = "GET /v1/network/health";
        using var request = new HttpRequestMessage(HttpMethod.Get, BaseUrl + "/v1/network/health");
        request.Headers.TryAddWithoutValidation("User-Agent", UserAgent);
        request.Headers.TryAddWithoutValidation("Accept", "application/json");
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        cts.CancelAfter(Timeout);
        try
        {
            using var response = await _http.SendAsync(request, cts.Token).ConfigureAwait(false);
            var data = await ReadBodyAsync(response, cts.Token).ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
                throw new TransportException($"{what}: HTTP {(int)response.StatusCode} {response.ReasonPhrase}");
            using var doc = JsonDocument.Parse(data.Length == 0 ? "{}"u8.ToArray() : data);
            return doc.RootElement.Clone();
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            throw new TransportException($"{what}: no answer within {Timeout.TotalSeconds:0.###} s");
        }
        catch (HttpRequestException e)
        {
            throw NetworkError(what, e);
        }
        catch (JsonException e)
        {
            throw new TransportException($"{what}: the answer is not JSON", e);
        }
    }

    /// <summary>Closes the UDP socket and the HTTPS connections.</summary>
    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _udp?.Dispose();
        _udp = null;
        _http.Dispose();
    }

    /// <summary>Closes the UDP socket and the HTTPS connections.</summary>
    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }

    // ------------------------------------------------------------ cadence

    /// <summary>The last traffic and advisories when this position must not be sent: same aircraft less than the
    /// minimum interval ago, or a fix that is not newer than the last one sent (the API would drop both).</summary>
    private (IReadOnlyList<TrafficItem> Traffic, IReadOnlyList<TrafficItem> Advisories)? Skip(Position position)
    {
        lock (_cadenceLock)
        {
            if (!_lastSent.TryGetValue(position.Id, out var last)) return null;
            if (_clock() - last.SentAt < MinInterval || position.LastUpdate <= last.LastUpdate)
            {
                _log?.Invoke($"position of {position.Id} not sent: less than {MinInterval.TotalSeconds}s after the previous one");
                return (last.Traffic, last.Advisories);
            }
            return null;
        }
    }

    // ------------------------------------------------------------ HTTPS

    private async Task<TrafficResult> TrafficAsync(string query, CancellationToken cancellationToken)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        using var answer = await RequestAsync("GET", "/v1/traffic", query, null, cancellationToken).ConfigureAwait(false);
        var root = answer.RootElement;
        var limits = new Dictionary<string, JsonElement>();
        if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty("limits", out var l)
                                                   && l.ValueKind == JsonValueKind.Object)
            foreach (var p in l.EnumerateObject()) limits[p.Name] = p.Value.Clone();
        var (traffic, advisories) = TrafficOf(root);
        return new TrafficResult(traffic, advisories, limits);
    }

    /// <summary>The aircraft and the advisories of an HTTPS answer. The API returns the advisories in their own
    /// array; an older server puts them among the aircraft, told apart by their type, and the result is the same.</summary>
    private static (List<TrafficItem> Traffic, List<TrafficItem> Advisories) TrafficOf(JsonElement root) =>
        TrafficItem.Split(ItemsOf(root, "traffic"), ItemsOf(root, "advisories"));

    private static List<TrafficItem> ItemsOf(JsonElement root, string name)
    {
        var items = new List<TrafficItem>();
        if (root.ValueKind == JsonValueKind.Object && root.TryGetProperty(name, out var t)
                                                   && t.ValueKind == JsonValueKind.Array)
            foreach (var item in t.EnumerateArray()) items.Add(TrafficItem.FromJson(item));
        return items;
    }

    private async Task<JsonDocument> RequestAsync(string method, string path, string query, byte[]? body,
        CancellationToken cancellationToken)
    {
        var raw = body ?? [];
        var gzipped = raw.Length > GzipAboveBytes;
        if (gzipped) raw = Gzip(raw);
        var host = _baseUri.Authority; // with the port when it is not the default one, as the Host header sends it
        var url = BaseUrl + path + (query.Length > 0 ? "?" + query : "");
        var what = $"{method} {path}";
        for (var attempt = 0; ; attempt++)
        {
            // A new date and nonce for every attempt: a nonce is accepted once.
            var date = DateTime.UtcNow.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'", CultureInfo.InvariantCulture);
            var nonce = Guid.NewGuid().ToString();
            var canonical = SsHmac.CanonicalRequest(method, path, query, host, date, nonce, raw);
            using var request = new HttpRequestMessage(new HttpMethod(method), url);
            request.Headers.Host = host;
            request.Headers.TryAddWithoutValidation("Authorization",
                SsHmac.AuthorizationHeader(Kid, SsHmac.SignHttp(_httpKey, canonical)));
            request.Headers.TryAddWithoutValidation("X-SS-Date", date);
            request.Headers.TryAddWithoutValidation("X-SS-Nonce", nonce);
            request.Headers.TryAddWithoutValidation("X-SS-Alg", SsHmac.Algorithm);
            request.Headers.TryAddWithoutValidation("Accept", "application/json");
            request.Headers.TryAddWithoutValidation("User-Agent", UserAgent);
            if (body is not null)
            {
                request.Content = new ByteArrayContent(raw);
                request.Content.Headers.TryAddWithoutValidation("Content-Type", "application/json");
                if (gzipped) request.Content.Headers.ContentEncoding.Add("gzip");
            }

            HttpStatusCode status;
            byte[] data;
            string? retryAfterHeader;
            string? reasonPhrase;
            using (var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken))
            {
                cts.CancelAfter(Timeout);
                try
                {
                    using var response = await _http.SendAsync(request, cts.Token).ConfigureAwait(false);
                    data = await ReadBodyAsync(response, cts.Token).ConfigureAwait(false);
                    status = response.StatusCode;
                    reasonPhrase = response.ReasonPhrase;
                    retryAfterHeader = response.Headers.NonValidated.TryGetValues("Retry-After", out var values)
                        ? values.FirstOrDefault()
                        : null;
                }
                catch (Exception e) when (e is HttpRequestException
                                          || (e is OperationCanceledException && !cancellationToken.IsCancellationRequested))
                {
                    var error = e is HttpRequestException h
                        ? NetworkError(what, h)
                        : new TransportException($"{what}: no answer within {Timeout.TotalSeconds:0.###} s", e);
                    if (IsCertificateError(e) || attempt >= MaxRetries) throw error; // retrying a certificate will not help
                    await Task.Delay(Backoff(attempt), cancellationToken).ConfigureAwait(false);
                    continue;
                }
            }

            var code = (int)status;
            if (code >= 200 && code < 300)
            {
                try
                {
                    return JsonDocument.Parse(data.Length == 0 ? "{}"u8.ToArray() : data);
                }
                catch (JsonException e)
                {
                    throw new TransportException($"{what}: the answer is not JSON", e);
                }
            }

            var refusal = RefusalOf(code, data, reasonPhrase);
            if (code == 429)
            {
                var retryAfter = ParseRetryAfter(retryAfterHeader);
                if (attempt >= MaxRetries) throw new RateLimitedException(refusal, retryAfter);
                var wait = retryAfter ?? Backoff(attempt);
                _log?.Invoke($"rate limited ({refusal.Reason}), waiting {wait.TotalSeconds:0.0}s as asked");
                await Task.Delay(wait, cancellationToken).ConfigureAwait(false);
            }
            else if (code is 502 or 503 or 504)
            {
                // The API or its front door is unavailable: the message itself is not at fault.
                if (attempt >= MaxRetries)
                    throw new TransportException($"{what}: {code} after {attempt + 1} attempts");
                await Task.Delay(Backoff(attempt), cancellationToken).ConfigureAwait(false);
            }
            else
            {
                // Other refusals are final: retrying the same message would be refused again.
                throw new RefusedException(refusal);
            }
        }
    }

    private static Refusal RefusalOf(int code, byte[] data, string? reasonPhrase)
    {
        JsonElement answer = default;
        try
        {
            if (data.Length > 0)
            {
                using var doc = JsonDocument.Parse(data);
                answer = doc.RootElement.Clone();
            }
        }
        catch (JsonException)
        {
            // Not JSON (a proxy's page, for example): the status says enough.
        }
        return new Refusal(code, Json.OptString(answer, "reason") ?? "http_" + code, Json.OptString(answer, "field"),
            Json.OptString(answer, "message") ?? reasonPhrase ?? "");
    }

    private static async Task<byte[]> ReadBodyAsync(HttpResponseMessage response, CancellationToken token)
    {
        var data = await response.Content.ReadAsByteArrayAsync(token).ConfigureAwait(false);
        // The handler decompresses gzip and drops the header; this covers a handler that did not.
        if (response.Content.Headers.ContentEncoding.Any(e => e.Contains("gzip", StringComparison.OrdinalIgnoreCase))
            && data.Length >= 2 && data[0] == 0x1f && data[1] == 0x8b)
        {
            using var input = new GZipStream(new MemoryStream(data), CompressionMode.Decompress);
            using var output = new MemoryStream();
            await input.CopyToAsync(output, token).ConfigureAwait(false);
            data = output.ToArray();
        }
        return data;
    }

    private static bool IsCertificateError(Exception e)
    {
        for (var inner = e; inner is not null; inner = inner.InnerException)
            if (inner is AuthenticationException) return true;
        return false;
    }

    private static TransportException NetworkError(string what, HttpRequestException e)
    {
        if (IsCertificateError(e))
            return new TransportException(
                $"{what}: the certificate of the API could not be verified ({e.InnerException?.Message ?? e.Message}). " +
                "The system has no usable certificate store: on Linux, install the ca-certificates package " +
                "(slim container images often leave it out); check that the system clock is right.", e);
        return new TransportException($"{what}: {e.Message}", e);
    }

    private static TimeSpan? ParseRetryAfter(string? value)
    {
        if (value is null || !double.TryParse(value.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var s)
                          || double.IsNaN(s))
            return null;
        return TimeSpan.FromSeconds(Math.Min(Math.Max(s, 0.0), 300.0));
    }

    /// <summary>1, 2, 4 seconds and so on, with jitter so that many devices do not retry together.</summary>
    internal static TimeSpan Backoff(int attempt) =>
        TimeSpan.FromSeconds(Math.Min(Math.Pow(2, attempt), 30) * (0.5 + Random.Shared.NextDouble() / 2));

    private static byte[] Gzip(byte[] data)
    {
        using var output = new MemoryStream();
        using (var gz = new GZipStream(output, CompressionLevel.Optimal, leaveOpen: true)) gz.Write(data);
        return output.ToArray();
    }

    private static byte[] JsonOf(Action<JsonText> write)
    {
        var w = new JsonText();
        write(w);
        return w.ToBytes();
    }

    private static string Num(double value) => value.ToString("R", CultureInfo.InvariantCulture);

    private static string? Int(int? value) => value?.ToString(CultureInfo.InvariantCulture);

    /// <summary>The <c>id</c> query value: your own aircraft's ids joined with commas, or null when there are none.</summary>
    /// <exception cref="ArgumentException">Too many ids, or an id the API would refuse.</exception>
    private static string? Ids(IReadOnlyList<string>? ids)
    {
        if (ids is null || ids.Count == 0) return null;
        if (ids.Count > MaxTrafficIds)
            throw new ArgumentException($"ids: at most {MaxTrafficIds} ids in one traffic query", nameof(ids));
        foreach (var id in ids)
            if (string.IsNullOrEmpty(id) || id.Length > 20 || id.Any(c => c <= ' ' || c > '~' || c == ','))
                throw new ArgumentException("ids: each id is 1 to 20 printable ASCII characters without spaces or commas",
                    nameof(ids));
        return string.Join(',', ids);
    }

    /// <summary>The query string, parameters in the given order, empty values left out, encoded as the reference
    /// does (letters, digits and <c>_.-~,</c> kept).</summary>
    internal static string Query(params (string Name, string? Value)[] parameters)
    {
        var sb = new StringBuilder();
        foreach (var (name, value) in parameters)
        {
            if (value is null) continue;
            if (sb.Length > 0) sb.Append('&');
            sb.Append(name).Append('=');
            foreach (var b in Encoding.UTF8.GetBytes(value))
            {
                var c = (char)b;
                if (char.IsAsciiLetterOrDigit(c) || c is '_' or '.' or '-' or '~' or ',') sb.Append(c);
                else sb.Append('%').Append(b.ToString("X2", CultureInfo.InvariantCulture));
            }
        }
        return sb.ToString();
    }

    // ------------------------------------------------------------ UDP

    /// <summary>One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
    /// aircraft replaces it (the older returns <c>Skipped</c>), so positions never pile up behind a slow link.</summary>
    private async Task<SendResult> SendUdpAsync(Position position, CancellationToken cancellationToken)
    {
        var datagram = UdpLayout == UdpLayout.Binary
            ? UdpCodec.BinaryDatagram(_kidBytes, _udpKey, position)
            : UdpCodec.TextDatagram(Kid, _udpKey, position);
        long ticket;
        lock (_waitingLock)
        {
            ticket = ++_tickets;
            _waiting[position.Id] = ticket;
        }
        await _udpLock.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            bool mine;
            lock (_waitingLock)
            {
                mine = _waiting.TryGetValue(position.Id, out var current) && current == ticket;
                if (mine) _waiting.Remove(position.Id);
            }
            if (!mine)
            {
                IReadOnlyList<TrafficItem> lastTraffic, lastAdvisories;
                lock (_cadenceLock)
                {
                    var found = _lastSent.TryGetValue(position.Id, out var l);
                    lastTraffic = found ? l.Traffic : [];
                    lastAdvisories = found ? l.Advisories : [];
                }
                return new SendResult(null, lastTraffic, lastAdvisories, Transport.Udp, true, LinkStatus);
            }
            ObjectDisposedException.ThrowIf(_disposed, this);
            _link.NoteSend(_clock());
            // A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
            if (_link.RebindDue(_clock()) && !await RebindAsync(cancellationToken).ConfigureAwait(false))
                return await UnansweredAsync(true, cancellationToken).ConfigureAwait(false);
            var transport = await OpenIfNeededAsync(cancellationToken).ConfigureAwait(false);
            if (transport is null) return await UnansweredAsync(true, cancellationToken).ConfigureAwait(false);
            try
            {
                transport.Drain();
                await transport.SendAsync(datagram, cancellationToken).ConfigureAwait(false);
            }
            catch (Exception e) when (e is not OperationCanceledException || !cancellationToken.IsCancellationRequested)
            {
                var failure = UdpTransportFailure.Classify(e);
                if (failure.IsOffline)
                {
                    Warn(failure.Message);
                    return await UnansweredAsync(true, cancellationToken).ConfigureAwait(false);
                }
                if (failure.IsDeadSocket)
                {
                    // The socket itself is gone (the system closed it): a fresh one at once, outside the backoff.
                    // This send counts as unanswered; the next one goes out on the new socket.
                    Warn(failure.Message);
                    await ReplaceTransportAsync(cancellationToken).ConfigureAwait(false);
                    return await UnansweredAsync(false, cancellationToken).ConfigureAwait(false);
                }
                throw new TransportException($"UDP {UdpHost}:{UdpPort}: {failure.Message}", e);
            }
            var replies = new SortedDictionary<int, Reply>();
            int? total = null;
            var deadline = _clock() + UdpReplyTimeout;
            while (total is null || replies.Count < total)
            {
                var remaining = deadline - _clock();
                if (remaining <= TimeSpan.Zero) break;
                byte[]? data;
                try
                {
                    data = await transport.ReceiveAsync(remaining, cancellationToken).ConfigureAwait(false);
                }
                catch (SocketException)
                {
                    data = null; // for example an ICMP error: no reply
                }
                if (data is null) break;
                Reply reply;
                try
                {
                    reply = UdpCodec.DecodeReply(data);
                }
                catch (Exception e) when (e is FormatException or ArgumentException or IndexOutOfRangeException
                                              or JsonException or InvalidOperationException or OverflowException)
                {
                    _log?.Invoke("ignored a datagram that is not a reply");
                    continue;
                }
                if (reply.Refusal is not null)
                {
                    // A refusal is a reply: the link works. A revoked key is told apart for the app.
                    Changed(_link.NoteReply(_clock(), reply.Refusal.Reason == "key_revoked"));
                    throw new RefusedException(reply.Refusal);
                }
                replies[reply.Index] = reply;
                total = reply.Total;
            }
            if (replies.Count == 0) return await UnansweredAsync(true, cancellationToken).ConfigureAwait(false);
            Changed(_link.NoteReply(_clock()));
            // The datagrams carry an advisory among the aircraft, told apart by its type: the app sees one shape.
            var (traffic, advisories) = TrafficItem.Split(replies.Values.SelectMany(r => r.Items), null);
            return new SendResult(true, traffic, advisories, Transport.Udp, false, LinkStatus);
        }
        finally
        {
            _udpLock.Release();
        }
    }

    /// <summary>The outcome of a send that got no reply: counted, never an error. When this unanswered send is the
    /// one that makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so the
    /// next position goes out on a fresh one without waiting for another send. Called under the UDP lock.</summary>
    private async Task<SendResult> UnansweredAsync(bool recover, CancellationToken cancellationToken)
    {
        Changed(_link.NoteUnanswered(_clock()));
        if (recover && _link.RebindDue(_clock())) await RebindAsync(cancellationToken).ConfigureAwait(false);
        return new SendResult(null, [], [], Transport.Udp, false, LinkStatus);
    }

    /// <summary>A rebind decided by the supervisor: counted for the backoff, then the flow is replaced.</summary>
    private Task<bool> RebindAsync(CancellationToken cancellationToken)
    {
        _link.NoteRebind(_clock(), _jitter(LinkSupervision.RebindJitter));
        return ReplaceTransportAsync(cancellationToken);
    }

    /// <summary>Closes the flow (exactly once) and opens a new one: the host is resolved again, the local port is new.</summary>
    private async Task<bool> ReplaceTransportAsync(CancellationToken cancellationToken)
    {
        _udp?.Dispose();
        _udp = null;
        return await OpenIfNeededAsync(cancellationToken).ConfigureAwait(false) is not null;
    }

    /// <summary>The current flow, or a new one when there is none or it broke. An open that fails or overruns the
    /// rebind limit leaves no flow: the send counts as unanswered and the next attempt follows the backoff.</summary>
    private async Task<IUdpTransport?> OpenIfNeededAsync(CancellationToken cancellationToken)
    {
        var current = _udp;
        if (current is not null && !current.IsBroken) return current;
        current?.Dispose();
        _udp = null;
        var fresh = _transportFactory(UdpHost, UdpPort);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        cts.CancelAfter(LinkSupervision.RebindTimeout);
        try
        {
            await fresh.OpenAsync(cts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            fresh.Dispose(); // a socket that opens after the limit is closed by the transport, never leaked
            Warn($"UDP: no network path to the API after {LinkSupervision.RebindTimeout.TotalSeconds:0.###} s");
            return null;
        }
        catch (Exception e) when (e is not OperationCanceledException)
        {
            fresh.Dispose();
            Warn(UdpTransportFailure.Classify(e).Message);
            return null;
        }
        if (_disposed)
        {
            fresh.Dispose();
            return null;
        }
        _udp = fresh;
        return fresh;
    }

    private void Changed(LinkState? state)
    {
        if (state is { } s) _observer.StateChanged?.Invoke(s);
    }

    private void Warn(string message)
    {
        if (!_link.ShouldWarn(_clock())) return;
        _log?.Invoke(message);
        _observer.Warning?.Invoke(message);
    }
}
