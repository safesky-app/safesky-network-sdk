using System.Net;
using System.Net.Sockets;

namespace SafeSky.Network;

// Link supervision (API specification 4.8): keeps the UDP link alive in flight.
//
// The only proof the link works is a reply from the server. Five seconds without a reply (since the last reply or,
// before any reply, since the first send), noticed at an unanswered send, rebind the socket (close, resolve the host
// again, bind on a new local port). Rebinds are spaced by a backoff with jitter,
// reset by the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
// counted. The app reads the state instead of catching a stream of errors.
//
// LinkSupervisor is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
// sdk/README.md run deterministically. The client owns one and drives it at every send.

/// <summary>The state of the UDP link, as the client sees it from the replies of the API.</summary>
public enum LinkState
{
    /// <summary>No reply yet since the client started.</summary>
    Connecting,

    /// <summary>The last send was answered.</summary>
    Connected,

    /// <summary>Sends went unanswered, under five seconds of silence since the last reply.</summary>
    Degraded,

    /// <summary>Five seconds without a reply; the client rebinds the socket with a backoff.</summary>
    Lost,

    /// <summary>The API answered that the key is revoked or suspended: the link works, the key does not. Replace
    /// the key in the SafeSky Network Developer Portal.</summary>
    KeyRevoked,
}

/// <summary>The link as the client sees it: the state and the counters behind it.</summary>
/// <param name="State">The state of the link.</param>
/// <param name="UnansweredSends">Consecutive sends without a reply.</param>
/// <param name="Rebinds">Rebinds of the socket since the last reply.</param>
/// <param name="SinceLastReply">Time since the last reply, null before the first one.</param>
public sealed record LinkStatus(LinkState State, int UnansweredSends, int Rebinds, TimeSpan? SinceLastReply);

/// <summary>The parameters of link supervision. The defaults are those of the specification, identical in every
/// library; change them only with a reason (a device that needs a shorter reply wait, a test).</summary>
public sealed class LinkSupervisionOptions
{
    /// <summary>Time without a reply (since the last reply or, before any reply, since the first send) after which
    /// an unanswered send makes the link lost and rebinds the socket. Default 5 s, the SafeSky app's own value.</summary>
    public TimeSpan SilenceBeforeRebind { get; init; } = TimeSpan.FromSeconds(5);

    /// <summary>Time between the first rebind and the next one; doubles up to <see cref="MaxRebindInterval"/>.
    /// Default 5 s.</summary>
    public TimeSpan MinRebindInterval { get; init; } = TimeSpan.FromSeconds(5);

    /// <summary>Cap of the time between two rebinds. Default 30 s.</summary>
    public TimeSpan MaxRebindInterval { get; init; } = TimeSpan.FromSeconds(30);

    /// <summary>Random time added to each interval, so that many devices do not rebind together. Default 1 s.</summary>
    public TimeSpan RebindJitter { get; init; } = TimeSpan.FromSeconds(1);

    /// <summary>How long a rebind (resolving the host and binding) may take before it counts as failed. Default 10 s.</summary>
    public TimeSpan RebindTimeout { get; init; } = TimeSpan.FromSeconds(10);

    /// <summary>Time after the first send during which <see cref="SafeSkyNetworkClient.NotifyNetworkChanged()"/> is
    /// ignored (phones emit a spurious connectivity event right after start). Default 3 s.</summary>
    public TimeSpan StartupGrace { get; init; } = TimeSpan.FromSeconds(3);

    /// <summary>Time between two offline warnings. Default 30 s.</summary>
    public TimeSpan OfflineWarningInterval { get; init; } = TimeSpan.FromSeconds(30);

    internal void Validate()
    {
        foreach (var (name, value) in new[]
                 {
                     ("SilenceBeforeRebind", SilenceBeforeRebind),
                     ("MinRebindInterval", MinRebindInterval), ("MaxRebindInterval", MaxRebindInterval),
                     ("RebindJitter", RebindJitter), ("RebindTimeout", RebindTimeout), ("StartupGrace", StartupGrace),
                     ("OfflineWarningInterval", OfflineWarningInterval),
                 })
            if (value < TimeSpan.Zero) throw new ArgumentException($"{name}: 0 or more");
        if (MaxRebindInterval < MinRebindInterval) throw new ArgumentException("MaxRebindInterval: at least MinRebindInterval");
    }
}

/// <summary>What the app wants to hear from the link: every state change, and the rate limited offline warnings.
/// Both are called on the task that sends; hand the value to your UI thread yourself.</summary>
public sealed class LinkObserver
{
    /// <summary>The link changed state.</summary>
    public Action<LinkState>? StateChanged { get; init; }

    /// <summary>An offline condition, at most once per <see cref="LinkSupervisionOptions.OfflineWarningInterval"/>.</summary>
    public Action<string>? Warning { get; init; }
}

/// <summary>How a UDP transport failed, in the three classes of the specification.</summary>
internal sealed class UdpTransportFailure : IOException
{
    internal enum FailureKind
    {
        /// <summary>No network can carry the datagram now: quiet, counts as unanswered.</summary>
        Offline,

        /// <summary>The socket itself is gone (the system closed it): rebind at once.</summary>
        DeadSocket,

        /// <summary>Anything else: raised to the caller.</summary>
        Other,
    }

    private static readonly string[] OfflineText =
    [
        "network is unreachable", "network is down", "no route to host", "host is down", "assign requested address",
        "connection refused", "connection reset", "operation not permitted", "timed out", "resource temporarily unavailable",
        "name or service not known", "nodename nor servname", "no such host is known",
    ];

    private static readonly string[] DeadText =
    [
        "bad file descriptor", "socket is closed", "socket closed", "not connected", "broken pipe", "not a socket",
        "cannot access a disposed object",
    ];

    public UdpTransportFailure(FailureKind kind, string message, Exception? inner = null) : base(message, inner) => Kind = kind;

    public FailureKind Kind { get; }

    public bool IsOffline => Kind == FailureKind.Offline;

    public bool IsDeadSocket => Kind == FailureKind.DeadSocket;

    /// <summary>The three classes of the specification, from the platform's errors: the socket error code first,
    /// the text of the message when there is none.</summary>
    public static UdpTransportFailure Classify(Exception e)
    {
        if (e is UdpTransportFailure f) return f;
        var text = $"UDP: {e.Message}";
        if (e is ObjectDisposedException) return new UdpTransportFailure(FailureKind.DeadSocket, text, e);
        var socket = e as SocketException ?? e.InnerException as SocketException;
        if (socket is not null)
        {
            switch (socket.SocketErrorCode)
            {
                case SocketError.NetworkUnreachable:
                case SocketError.NetworkDown:
                case SocketError.NetworkReset:
                case SocketError.HostUnreachable:
                case SocketError.HostDown:
                case SocketError.AddressNotAvailable:
                case SocketError.ConnectionRefused:
                case SocketError.ConnectionReset:
                case SocketError.TimedOut:
                case SocketError.WouldBlock:
                case SocketError.TryAgain:
                case SocketError.HostNotFound:
                case SocketError.NoData:
                case SocketError.NoRecovery:
                case SocketError.SystemNotReady:
                    return new UdpTransportFailure(FailureKind.Offline, text, e);
                case SocketError.NotSocket:
                case SocketError.OperationAborted:
                case SocketError.Shutdown:
                case SocketError.NotConnected:
                case SocketError.Disconnecting:
                    return new UdpTransportFailure(FailureKind.DeadSocket, text, e);
            }
        }
        var lower = e.Message.ToLowerInvariant();
        if (OfflineText.Any(lower.Contains)) return new UdpTransportFailure(FailureKind.Offline, text, e);
        if (DeadText.Any(lower.Contains)) return new UdpTransportFailure(FailureKind.DeadSocket, text, e);
        return new UdpTransportFailure(FailureKind.Other, text, e);
    }
}

/// <summary>One UDP flow to the API. <see cref="DatagramTransport"/> is the real one; tests inject a fake.</summary>
internal interface IUdpTransport : IDisposable
{
    /// <summary>Resolves the host and binds a socket on a new local port. Honours the token (the rebind limit).</summary>
    Task OpenAsync(CancellationToken cancellationToken);

    /// <summary>Sends one datagram. Throws, classified by <see cref="UdpTransportFailure.Classify"/>.</summary>
    Task SendAsync(byte[] datagram, CancellationToken cancellationToken);

    /// <summary>The next datagram received, or null when none came within the timeout.</summary>
    Task<byte[]?> ReceiveAsync(TimeSpan timeout, CancellationToken cancellationToken);

    /// <summary>Drops late replies to an earlier datagram.</summary>
    void Drain();

    /// <summary>Whether the flow reported an error and must be replaced.</summary>
    bool IsBroken { get; }
}

/// <summary>The real transport: a <see cref="UdpClient"/> on an ephemeral port, the host resolved at open.</summary>
internal sealed class DatagramTransport(string host, int port) : IUdpTransport
{
    private UdpClient? _udp;
    private IPEndPoint? _target;
    private bool _disposed;

    public bool IsBroken => false;

    public async Task OpenAsync(CancellationToken cancellationToken)
    {
        // Resolved at every open: a rebind after a network change never reuses a stale address.
        var addresses = IPAddress.TryParse(host, out var literal)
            ? [literal]
            : await Dns.GetHostAddressesAsync(host, cancellationToken).ConfigureAwait(false);
        if (addresses.Length == 0) throw new UdpTransportFailure(UdpTransportFailure.FailureKind.Offline, $"UDP {host}: no address");
        var target = new IPEndPoint(addresses[0], port);
        var udp = new UdpClient(target.AddressFamily);
        if (OperatingSystem.IsWindows())
        {
            // Without this, an ICMP "port unreachable" makes the next receive fail on Windows.
            const int SioUdpConnReset = -1744830452;
            udp.Client.IOControl(SioUdpConnReset, [0, 0, 0, 0], null);
        }
        if (_disposed)
        {
            // Disposed while opening (the rebind limit passed): never leaked.
            udp.Dispose();
            throw new UdpTransportFailure(UdpTransportFailure.FailureKind.DeadSocket, "UDP: closed while opening");
        }
        _udp = udp;
        _target = target;
    }

    public Task SendAsync(byte[] datagram, CancellationToken cancellationToken)
    {
        var udp = _udp;
        if (udp is null || _target is null)
            throw new UdpTransportFailure(UdpTransportFailure.FailureKind.DeadSocket, "UDP: the socket is closed");
        return udp.SendAsync(datagram, _target, cancellationToken).AsTask();
    }

    public async Task<byte[]?> ReceiveAsync(TimeSpan timeout, CancellationToken cancellationToken)
    {
        var udp = _udp;
        if (udp is null || timeout <= TimeSpan.Zero) return null;
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        cts.CancelAfter(timeout);
        try
        {
            var received = await udp.ReceiveAsync(cts.Token).ConfigureAwait(false);
            return received.Buffer;
        }
        catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
        {
            return null;
        }
    }

    public void Drain()
    {
        var udp = _udp;
        if (udp is null) return;
        var buffer = new byte[65535];
        try
        {
            while (udp.Available > 0) udp.Client.Receive(buffer);
        }
        catch (SocketException)
        {
            // Nothing left to drop.
        }
        catch (ObjectDisposedException)
        {
            // Closed meanwhile.
        }
    }

    public void Dispose()
    {
        _disposed = true;
        _udp?.Dispose();
        _udp = null;
        _target = null;
    }
}

/// <summary>The state machine of link supervision. Times are a monotonic clock as elapsed <see cref="TimeSpan"/>s.
/// Thread safe.</summary>
internal sealed class LinkSupervisor(LinkSupervisionOptions options)
{
    private readonly object _lock = new();
    private LinkState _state = LinkState.Connecting;
    private int _unanswered;
    private int _rebinds;
    private TimeSpan? _lastReplyAt;
    private TimeSpan? _nextRebindAt;
    private TimeSpan? _firstSendAt;
    private bool _rebindRequested;
    private string? _lastNetwork;
    private TimeSpan? _lastWarningAt;

    public LinkSupervisionOptions Options { get; } = options;

    /// <summary>Marks a send about to go; the startup grace counts from the first one.</summary>
    public void NoteSend(TimeSpan now)
    {
        lock (_lock) _firstSendAt ??= now;
    }

    /// <summary>Whether the socket must be rebound now: a platform signal asked for it, or the link is lost and
    /// the backoff allows another attempt.</summary>
    public bool RebindDue(TimeSpan now)
    {
        lock (_lock)
        {
            if (_rebindRequested) return true;
            if (_state != LinkState.Lost) return false;
            return _nextRebindAt is null || now >= _nextRebindAt;
        }
    }

    /// <summary>Records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s and
    /// so on, plus the jitter.</summary>
    public void NoteRebind(TimeSpan now, TimeSpan jitter)
    {
        lock (_lock)
        {
            _rebindRequested = false;
            _rebinds += 1;
            var seconds = Math.Min(Options.MinRebindInterval.TotalSeconds * Math.Pow(2, _rebinds - 1),
                Options.MaxRebindInterval.TotalSeconds);
            var wait = TimeSpan.FromSeconds(seconds) + jitter;
            _nextRebindAt = now + (wait < TimeSpan.Zero ? TimeSpan.Zero : wait);
        }
    }

    /// <summary>A reply came back: the link works. Returns the new state when it changed, else null.</summary>
    public LinkState? NoteReply(TimeSpan now, bool keyRevoked = false)
    {
        lock (_lock)
        {
            _unanswered = 0;
            _rebinds = 0;
            _nextRebindAt = null;
            _rebindRequested = false;
            _lastReplyAt = now;
            return Transition(keyRevoked ? LinkState.KeyRevoked : LinkState.Connected);
        }
    }

    /// <summary>A send got no reply (or could not leave). The silence is the time since the last reply (before any
    /// reply, since the first send); at five seconds of it the link is lost. Returns the new state when it changed,
    /// else null.</summary>
    public LinkState? NoteUnanswered(TimeSpan now)
    {
        lock (_lock)
        {
            _unanswered += 1;
            var since = _lastReplyAt ?? _firstSendAt;
            var silence = since is null ? TimeSpan.Zero : now - since.Value;
            if (silence >= Options.SilenceBeforeRebind) return Transition(LinkState.Lost);
            // Before the first reply the client is still connecting, not degraded.
            if (_lastReplyAt is null && _state == LinkState.Connecting) return null;
            return Transition(LinkState.Degraded);
        }
    }

    /// <summary>The platform says the network changed. Ignored during the startup grace and before the first send, and
    /// when <paramref name="network"/> names the network of the previous signal that carried one (the same network
    /// reported again). Returns whether it was taken into account.</summary>
    public bool NoteNetworkChanged(TimeSpan now, string? network = null)
    {
        lock (_lock)
        {
            if (network is not null)
            {
                // The identity is recorded even during the grace: the same network reported later is a repeat.
                if (network == _lastNetwork) return false;
                _lastNetwork = network;
            }
            if (_firstSendAt is null || now - _firstSendAt.Value < Options.StartupGrace) return false;
            _rebinds = 0;
            _nextRebindAt = null;
            _rebindRequested = true;
            return true;
        }
    }

    /// <summary>Whether an offline warning may be emitted now (one per OfflineWarningInterval).</summary>
    public bool ShouldWarn(TimeSpan now)
    {
        lock (_lock)
        {
            if (_lastWarningAt is not null && now - _lastWarningAt.Value < Options.OfflineWarningInterval) return false;
            _lastWarningAt = now;
            return true;
        }
    }

    public LinkStatus Status(TimeSpan now)
    {
        lock (_lock)
            return new LinkStatus(_state, _unanswered, _rebinds, _lastReplyAt is null ? null : now - _lastReplyAt.Value);
    }

    private LinkState? Transition(LinkState next)
    {
        if (next == _state) return null;
        _state = next;
        return next;
    }
}
