namespace SafeSky.Network;

/// <summary>The addresses of one SafeSky Network (specification 8.2 and 8.3). The prefix of the key picks one.</summary>
/// <param name="BaseUrl">The HTTPS address.</param>
/// <param name="UdpHost">The UDP host.</param>
/// <param name="UdpPort">The UDP port.</param>
public sealed record NetworkAddress(string BaseUrl, string UdpHost, int UdpPort)
{
    /// <summary>The sandbox, for keys that start with <c>ssn_test_</c>.</summary>
    public static readonly NetworkAddress Sandbox =
        new("https://sandbox-api.safesky-network.com", "sandbox-udp.safesky-network.com", 52100);

    /// <summary>The live Network, for keys that start with <c>ssn_live_</c>.</summary>
    public static readonly NetworkAddress Production =
        new("https://api.safesky-network.com", "udp.safesky-network.com", 52100);
}

/// <summary>The options of a <see cref="SafeSkyNetworkClient"/>. Every option has a default.</summary>
public sealed class SafeSkyNetworkClientOptions
{
    /// <summary>The transport of <see cref="SafeSkyNetworkClient.SendPositionAsync"/> unless a call says otherwise:
    /// UDP (default, for devices in the air) or HTTPS (for servers).</summary>
    public Transport Transport { get; set; } = Transport.Udp;

    /// <summary>Binary (default, the smallest datagram) or text (readable, for debugging).</summary>
    public UdpLayout UdpLayout { get; set; } = UdpLayout.Binary;

    /// <summary>Overrides the HTTPS address, for example <c>http://localhost:8090</c> for a local API.</summary>
    public string? BaseUrl { get; set; }

    /// <summary>Overrides the UDP host.</summary>
    public string? UdpHost { get; set; }

    /// <summary>Overrides the UDP port.</summary>
    public int? UdpPort { get; set; }

    /// <summary>How long to wait for an HTTPS answer. Default 10 seconds.</summary>
    public TimeSpan Timeout { get; set; } = TimeSpan.FromSeconds(10);

    /// <summary>How long to wait for the UDP replies. Default 1.5 seconds.</summary>
    public TimeSpan UdpReplyTimeout { get; set; } = TimeSpan.FromSeconds(1.5);

    /// <summary>Retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error. Default 3.</summary>
    public int MaxRetries { get; set; } = 3;

    /// <summary>Time between two positions of the same aircraft. Faster positions are not sent. Default 1 second.</summary>
    public TimeSpan MinInterval { get; set; } = TimeSpan.FromSeconds(1);

    /// <summary>Receives debug messages (a position not sent, a wait after 429, an ignored datagram). Default none.</summary>
    public Action<string>? Log { get; set; }

    /// <summary>The parameters of link supervision (API specification 4.8). The defaults are those of the
    /// specification.</summary>
    public LinkSupervisionOptions LinkSupervision { get; set; } = new();
}
