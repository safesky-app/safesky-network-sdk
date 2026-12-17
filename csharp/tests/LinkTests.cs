using System.Net.Sockets;

namespace SafeSky.Network.Tests;

/// <summary>
/// The shared link scenarios of sdk/README.md (S1 to S15), against a fake transport and a fake clock: no test
/// sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send in
/// .NET never blocks (its task reports the outcome).
/// </summary>
public sealed class LinkTests
{
    private const string Key = "ssn_test_unittest0000000000000000000000000000000000";

    private static readonly TrafficItem Other = new()
    {
        Id = "SN0123456789", Latitude = 50.7, Longitude = 4.4, Altitude = 600, LastUpdate = 1763200000,
        GroundSpeed = 30, Course = 90, AircraftType = "GLIDER", Status = "AIRBORNE", Distance = 1500,
    };

    /// <summary>What the fake transport does with the next send.</summary>
    private sealed record Behaviour(string Kind, object? Value = null);

    /// <summary>The fake link: makes the transports, scripts them, counts the opens and gives a new local port each
    /// time. The last behaviour repeats.</summary>
    private sealed class FakeLink
    {
        private readonly object _lock = new();
        private List<Behaviour> _script = [new Behaviour("reply")];
        public readonly List<FakeTransport> Transports = [];
        public readonly List<byte[]> Sent = [];
        public volatile bool OpenFails;
        public TimeSpan OpenHangs = TimeSpan.Zero;

        public int Opens { get { lock (_lock) return Transports.Count; } }

        public int SentCount { get { lock (_lock) return Sent.Count; } }

        public void Set(params Behaviour[] behaviours)
        {
            lock (_lock) _script = [.. behaviours];
        }

        public Behaviour Next()
        {
            lock (_lock)
            {
                if (_script.Count > 1)
                {
                    var first = _script[0];
                    _script.RemoveAt(0);
                    return first;
                }
                return _script[0];
            }
        }

        public void Record(byte[] datagram)
        {
            lock (_lock) Sent.Add(datagram);
        }

        public FakeTransport Make(string host, int port)
        {
            lock (_lock)
            {
                var t = new FakeTransport(this, 40000 + Transports.Count + 1);
                Transports.Add(t);
                return t;
            }
        }
    }

    private sealed class FakeTransport(FakeLink link, int port) : IUdpTransport
    {
        public readonly int Port = port;
        private readonly Queue<byte[]> _mailbox = new();
        public int Closes;

        public bool IsBroken => false;

        public async Task OpenAsync(CancellationToken cancellationToken)
        {
            if (link.OpenFails) throw new SocketException((int)SocketError.NetworkUnreachable);
            if (link.OpenHangs > TimeSpan.Zero) await Task.Delay(link.OpenHangs, cancellationToken);
        }

        public async Task SendAsync(byte[] datagram, CancellationToken cancellationToken)
        {
            link.Record(datagram);
            var b = link.Next();
            switch (b.Kind)
            {
                case "reply": lock (_mailbox) _mailbox.Enqueue(Replies.BinaryReply(1, 1, [Other])); break;
                case "silent": break;
                case "refuse": lock (_mailbox) _mailbox.Enqueue(Replies.BinaryRefusal((Refusal)b.Value!)); break;
                case "offline": throw new SocketException((int)SocketError.NetworkUnreachable);
                case "dead": throw new ObjectDisposedException("UdpClient");
                case "other": throw new SocketException((int)SocketError.AccessDenied);
                case "hold":
                    await Task.Delay((TimeSpan)b.Value!, cancellationToken);
                    throw new SocketException((int)SocketError.NetworkUnreachable);
                default: throw new InvalidOperationException(b.Kind);
            }
        }

        public Task<byte[]?> ReceiveAsync(TimeSpan timeout, CancellationToken cancellationToken)
        {
            lock (_mailbox) return Task.FromResult(_mailbox.Count > 0 ? _mailbox.Dequeue() : null);
        }

        public void Drain()
        {
            lock (_mailbox) _mailbox.Clear();
        }

        public void Dispose() => Interlocked.Increment(ref Closes);
    }

    private sealed class FakeClock
    {
        public TimeSpan Now = TimeSpan.FromDays(1);

        public void Advance(double seconds) => Now += TimeSpan.FromSeconds(seconds);
    }

    private sealed class Scene : IDisposable
    {
        public readonly FakeLink Link = new();
        public readonly FakeClock Clock = new();
        public readonly List<LinkState> States = [];
        public readonly List<string> Warnings = [];
        public readonly SafeSkyNetworkClient Client;
        private long _tick;

        public Scene()
        {
            Client = new SafeSkyNetworkClient(Key, new SafeSkyNetworkClientOptions
            {
                UdpHost = "udp.test", UdpPort = 52100, MinInterval = TimeSpan.Zero,
                LinkSupervision = new LinkSupervisionOptions { RebindTimeout = TimeSpan.FromMilliseconds(50) },
            });
            Client.UseTestHooks(() => Clock.Now, Link.Make, _ => TimeSpan.FromMilliseconds(500));
            Client.SetLinkObserver(new LinkObserver
            {
                StateChanged = s => { lock (States) States.Add(s); },
                Warning = m => { lock (Warnings) Warnings.Add(m); },
            });
        }

        /// <summary>A position of the same aircraft with a fix one second newer than the previous one.</summary>
        public Position Fix() => new()
        {
            Id = "link-1", Latitude = 50.6943, Longitude = 4.3907, Altitude = 450, GroundSpeed = 42, Course = 270,
            AircraftType = AircraftTypes.Motorplane, LastUpdate = 1_763_200_000 + Interlocked.Increment(ref _tick),
        };

        public Task<SendResult> Send() => Client.SendPositionAsync(Fix());

        public async Task SendMany(int n)
        {
            for (var i = 0; i < n; i++) await Send();
        }

        /// <summary>Unanswered sends, the clock advanced 2 s before each one as the shared scenarios ask: the fake
        /// sends take no time, so the silence since the last reply is 2 s (degraded), 4 s (degraded), 6 s (lost).</summary>
        public async Task SendQuiet(int n)
        {
            for (var i = 0; i < n; i++)
            {
                Clock.Advance(2);
                await Send();
            }
        }

        /// <summary>A first reply: the link is connected on its first socket.</summary>
        public async Task Connect()
        {
            var first = await Send();
            Assert.Equal(true, first.Accepted);
            Assert.Equal(LinkState.Connected, first.Link!.State);
            Assert.Equal(1, Link.Opens, "opens");
        }

        public void Dispose() => Client.Dispose();
    }

    public static IEnumerable<(string, Func<Task>)> All()
    {
        (string, Func<Task>) T(string name, Func<Scene, Task> test) => ("link: " + name, async () =>
        {
            using var scene = new Scene();
            await test(scene);
        });

        return
        [
            T("link_s1_quiet_link", S1),
            T("link_s2_backoff", S2),
            T("link_s3_reply_resets", S3),
            T("link_s4_refusal_is_life", S4),
            T("link_s5_platform_signal", S5),
            T("link_s6_rebind_fails", S6),
            T("link_s7_dead_socket", S7),
            T("link_s8_offline_errors_are_quiet", S8),
            T("link_s9_other_errors_surface", S9),
            T("link_s11_replace_never_queue", S11),
            T("link_s12_state_is_exposed", S12),
            T("link_s13_clock_jumps_are_ignored", S13),
            T("link_s14_key_revoked", S14),
            T("link_s15_repeated_platform_signal", S15),
            T("before the first reply the state stays connecting, then lost", ConnectingThenLost),
            T("five seconds of silence make one unanswered send lost directly", FiveSecondsThenOneSilentSend),
            T("the platform errors are classified", Classified),
        ];
    }

    private static async Task S1(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        s.Clock.Advance(2);
        var r1 = await s.Send();
        Assert.Equal(null, r1.Accepted);
        Assert.Equal(LinkState.Degraded, r1.Link!.State);
        Assert.Equal(1, r1.Link.UnansweredSends);
        Assert.Equal(1, s.Link.Opens, "the first unanswered send (2 s of silence) does not rebind");
        s.Clock.Advance(2);
        var r2 = await s.Send();
        Assert.Equal(LinkState.Degraded, r2.Link!.State);
        Assert.Equal(1, s.Link.Opens, "the second unanswered send (4 s of silence) does not rebind");
        s.Clock.Advance(2);
        var r3 = await s.Send();
        Assert.Equal(LinkState.Lost, r3.Link!.State);
        Assert.Equal(3, r3.Link.UnansweredSends);
        Assert.Equal(1, r3.Link.Rebinds);
        Assert.Equal(2, s.Link.Opens, "the first unanswered send at 5 s of silence or more (here 6 s) rebinds: a new transport, the host resolved again");
        Assert.Equal(2, s.Link.Transports.Select(t => t.Port).Distinct().Count(), "the local port is new");
        Assert.Equal(1, s.Link.Transports[0].Closes, "the old socket is closed once");
    }

    private static async Task S2(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        Assert.Equal(2, s.Link.Opens, "opens");
        // The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
        // here). Sends in between go on through the current socket.
        foreach (var (expected, interval) in new[] { (3, 5.0), (4, 10.0), (5, 20.0), (6, 30.0), (7, 30.0) })
        {
            var before = s.Link.SentCount;
            s.Clock.Advance(interval + 0.4);
            await s.Send();
            Assert.Equal(expected - 1, s.Link.Opens, $"no rebind {interval + 0.4} s after the previous one");
            Assert.Equal(before + 1, s.Link.SentCount, "the send went on through the current socket");
            s.Clock.Advance(0.1);
            await s.Send();
            Assert.Equal(expected, s.Link.Opens, $"a rebind {interval + 0.5} s after the previous one");
        }
    }

    private static async Task S3(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        s.Clock.Advance(5.5);
        await s.Send();
        Assert.Equal(3, s.Link.Opens, "opens");
        s.Link.Set(new Behaviour("reply"));
        var back = await s.Send();
        Assert.Equal(LinkState.Connected, back.Link!.State);
        Assert.Equal(0, back.Link.UnansweredSends);
        Assert.Equal(0, back.Link.Rebinds);
        Assert.Equal(TimeSpan.Zero, back.Link.SinceLastReply);
        // The next outage starts again at 5 s of silence and at the first interval.
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        Assert.Equal(4, s.Link.Opens, "opens");
        s.Clock.Advance(5.4);
        await s.Send();
        Assert.Equal(4, s.Link.Opens, "opens");
        s.Clock.Advance(0.1);
        await s.Send();
        Assert.Equal(5, s.Link.Opens, "opens");
    }

    private static async Task S4(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"), new Behaviour("silent"), new Behaviour("refuse", new Refusal(422, "units", "altitude", "m")));
        await s.SendQuiet(2);
        var e = await Assert.ThrowsAsync<RefusedException>(() => s.Send());
        Assert.Equal("units", e.Reason);
        var status = s.Client.LinkStatus;
        Assert.Equal(LinkState.Connected, status.State);
        Assert.Equal(0, status.UnansweredSends);
        Assert.Equal(1, s.Link.Opens, "a refusal is a reply: no rebind");
    }

    private static async Task S5(Scene s)
    {
        await s.Connect();
        // Within the startup grace the signal changes nothing.
        s.Clock.Advance(2.9);
        s.Client.NotifyNetworkChanged();
        await s.Send();
        Assert.Equal(1, s.Link.Opens, "opens");
        // After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
        s.Clock.Advance(0.1);
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        Assert.Equal(2, s.Link.Opens, "opens");
        s.Clock.Advance(1);
        s.Client.NotifyNetworkChanged();
        await s.Send();
        Assert.Equal(3, s.Link.Opens, "the next send rebinds first");
        s.Clock.Advance(5.4);
        await s.Send();
        Assert.Equal(3, s.Link.Opens, "opens");
        s.Clock.Advance(0.1);
        await s.Send();
        Assert.Equal(4, s.Link.Opens, "opens");
    }

    private static async Task S15(Scene s)
    {
        await s.Connect();
        // The first report of a network is recorded, even during the grace.
        s.Client.NotifyNetworkChanged("100:cellular");
        s.Clock.Advance(3.1);
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        Assert.Equal(2, s.Link.Opens, "opens");
        // The same network reported again, after the grace, changes nothing: the backoff holds.
        s.Clock.Advance(1);
        s.Client.NotifyNetworkChanged("100:cellular");
        await s.Send();
        Assert.Equal(2, s.Link.Opens, "a repeated signal for the same network does not rebind");
        // Another network does.
        s.Client.NotifyNetworkChanged("101:wifi");
        await s.Send();
        Assert.Equal(3, s.Link.Opens, "a new network rebinds at the next send");
        // Without an identity, every signal counts, as before.
        s.Clock.Advance(1);
        s.Client.NotifyNetworkChanged();
        await s.Send();
        Assert.Equal(4, s.Link.Opens, "opens");
    }

    private static async Task S6(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        s.Link.OpenFails = true;
        await s.SendQuiet(3);
        Assert.Equal(1, s.Link.Transports[0].Closes, "the old socket is closed exactly once");
        Assert.Equal(2, s.Link.Opens, "opens");
        Assert.Equal(1, s.Link.Transports[1].Closes, "the transport that refused to open is not left half open");
        // The client stays usable: the send returns unanswered, and a rebind follows the backoff. An open that
        // overruns the rebind limit (10 s in the field, 50 ms in this scene so the test does not wait) is given up.
        s.Link.OpenFails = false;
        s.Link.OpenHangs = TimeSpan.FromMilliseconds(200);
        s.Clock.Advance(5.5);
        var held = await s.Send();
        Assert.Equal(null, held.Accepted);
        Assert.Equal(LinkState.Lost, held.Link!.State);
        Assert.Equal(2, held.Link.Rebinds);
        Assert.Equal(1, s.Link.Transports[2].Closes, "a transport that overran the limit is closed, not leaked");
        s.Link.OpenHangs = TimeSpan.Zero;
        s.Link.Set(new Behaviour("reply"));
        s.Clock.Advance(10.5);
        var back = await s.Send();
        Assert.Equal(LinkState.Connected, back.Link!.State);
    }

    private static async Task S7(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("dead"), new Behaviour("reply"));
        s.Clock.Advance(2);
        var dead = await s.Send();
        Assert.Equal(null, dead.Accepted);
        Assert.Equal(LinkState.Degraded, dead.Link!.State);
        Assert.Equal(0, dead.Link.Rebinds, "a dead socket is replaced outside the backoff");
        Assert.Equal(2, s.Link.Opens, "the socket is replaced at once");
        Assert.Equal(1, s.Link.Transports[0].Closes, "closes");
        var back = await s.Send();
        Assert.Equal(LinkState.Connected, back.Link!.State);
        Assert.Equal(3, s.Link.SentCount, "connect, the dead send, the next one: the dead send was not retried");
    }

    private static async Task S8(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("offline"));
        await s.SendQuiet(5);
        var status = s.Client.LinkStatus;
        Assert.Equal(LinkState.Lost, status.State);
        Assert.Equal(5, status.UnansweredSends);
        Assert.Equal(1, s.Warnings.Count, "one warning in 30 s whatever the number of sends");
        s.Clock.Advance(30);
        await s.Send();
        Assert.Equal(2, s.Warnings.Count, "warnings");
    }

    private static async Task S9(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("other"));
        var e = await Assert.ThrowsAsync<TransportException>(() => s.Send());
        Assert.True(e.Message.StartsWith("UDP udp.test:52100"), "message names the socket: " + e.Message);
        var status = s.Client.LinkStatus;
        Assert.Equal(LinkState.Connected, status.State);
        Assert.Equal(0, status.UnansweredSends);
    }

    private static async Task S11(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("hold", TimeSpan.FromMilliseconds(300)), new Behaviour("reply"));
        var a = s.Fix();
        var b = s.Fix();
        var c = s.Fix();
        var first = s.Client.SendPositionAsync(a);
        await Task.Delay(50);
        var second = s.Client.SendPositionAsync(b);
        await Task.Delay(50);
        var third = s.Client.SendPositionAsync(c);
        var results = await Task.WhenAll(first, second, third);
        Assert.Equal(null, results[0].Accepted);
        Assert.True(results[1].Skipped, "the older waiting position was replaced");
        Assert.Equal(true, results[2].Accepted);
        Assert.Equal(3, s.Link.SentCount, "connect, the held send, the newest: never the replaced one");
    }

    private static async Task S12(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        await s.SendQuiet(3);
        s.Link.Set(new Behaviour("reply"));
        var back = await s.Send();
        Assert.Equal(LinkState.Connected, back.Link!.State);
        Assert.SequenceEqual([LinkState.Connected, LinkState.Degraded, LinkState.Lost, LinkState.Connected], s.States, "states");
    }

    private static async Task S13(Scene s)
    {
        await s.Connect();
        s.Clock.Advance(3600);
        var later = await s.Send();
        Assert.Equal(LinkState.Connected, later.Link!.State);
        Assert.Equal(1, s.Link.Opens, "time alone never rebinds: only unanswered sends do");
        // The fake clock stands for the monotonic clock: an hour of it without a reply is an hour of silence, so
        // the first unanswered send after it is lost (revised 8 December 2026; degraded before).
        s.Link.Set(new Behaviour("silent"));
        s.Clock.Advance(3600);
        var quiet = await s.Send();
        Assert.Equal(LinkState.Lost, quiet.Link!.State);
        Assert.Equal(1, quiet.Link.Rebinds);
        Assert.Equal(2, s.Link.Opens, "opens");
    }

    private static async Task S14(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("refuse", new Refusal(403, "key_revoked", null, "This key is revoked.")));
        for (var i = 0; i < 2; i++)
        {
            var e = await Assert.ThrowsAsync<RefusedException>(() => s.Send());
            Assert.Equal(("key_revoked", 403), (e.Reason, e.Status));
        }
        var status = s.Client.LinkStatus;
        Assert.Equal(LinkState.KeyRevoked, status.State);
        Assert.Equal(1, s.Link.Opens, "the link works, the key does not: no rebind");
        Assert.SequenceEqual([LinkState.Connected, LinkState.KeyRevoked], s.States, "states");
        s.Link.Set(new Behaviour("reply"));
        var back = await s.Send();
        Assert.Equal(LinkState.Connected, back.Link!.State);
    }

    private static async Task ConnectingThenLost(Scene s)
    {
        // Before any reply the silence counts from the first send.
        s.Link.Set(new Behaviour("silent"));
        var r1 = await s.Send();
        Assert.Equal(LinkState.Connecting, r1.Link!.State);
        s.Clock.Advance(2.5);
        var r2 = await s.Send();
        Assert.Equal(LinkState.Connecting, r2.Link!.State, "2.5 s of silence since the first send: still connecting, never degraded");
        Assert.Equal(1, s.Link.Opens, "opens");
        s.Clock.Advance(2.5);
        var r3 = await s.Send();
        Assert.Equal(LinkState.Lost, r3.Link!.State, "5 s of silence since the first send: lost");
        Assert.Equal(2, s.Link.Opens, "opens");
        Assert.SequenceEqual([LinkState.Lost], s.States, "states");
    }

    private static async Task FiveSecondsThenOneSilentSend(Scene s)
    {
        await s.Connect();
        s.Link.Set(new Behaviour("silent"));
        s.Clock.Advance(5);
        var r = await s.Send();
        Assert.Equal(LinkState.Lost, r.Link!.State, "one unanswered send at 5 s of silence is lost directly, never degraded");
        Assert.Equal(1, r.Link.UnansweredSends);
        Assert.Equal(1, r.Link.Rebinds);
        Assert.Equal(2, s.Link.Opens, "the send that made the link lost rebinds");
        Assert.SequenceEqual([LinkState.Connected, LinkState.Lost], s.States, "states");
    }

    private static Task Classified(Scene _)
    {
        static UdpTransportFailure.FailureKind Kind(Exception e) => UdpTransportFailure.Classify(e).Kind;
        Assert.Equal(UdpTransportFailure.FailureKind.Offline, Kind(new SocketException((int)SocketError.NetworkUnreachable)));
        Assert.Equal(UdpTransportFailure.FailureKind.Offline, Kind(new SocketException((int)SocketError.HostNotFound)));
        Assert.Equal(UdpTransportFailure.FailureKind.Offline, Kind(new SocketException((int)SocketError.ConnectionRefused)));
        Assert.Equal(UdpTransportFailure.FailureKind.Offline, Kind(new IOException("sendto failed: EPERM (Operation not permitted)")));
        Assert.Equal(UdpTransportFailure.FailureKind.DeadSocket, Kind(new ObjectDisposedException("UdpClient")));
        Assert.Equal(UdpTransportFailure.FailureKind.DeadSocket, Kind(new SocketException((int)SocketError.NotSocket)));
        Assert.Equal(UdpTransportFailure.FailureKind.DeadSocket, Kind(new IOException("Bad file descriptor")));
        Assert.Equal(UdpTransportFailure.FailureKind.Other, Kind(new SocketException((int)SocketError.AccessDenied)));
        Assert.Equal(UdpTransportFailure.FailureKind.Other, Kind(new SocketException((int)SocketError.AddressAlreadyInUse)));
        return Task.CompletedTask;
    }
}
