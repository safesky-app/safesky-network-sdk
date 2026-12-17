using System.Text.Json;

namespace SafeSky.Network;

/// <summary>The transport of a position: UDP (for devices in the air) or HTTPS (for servers).</summary>
public enum Transport
{
    /// <summary>One datagram per position, the traffic comes back in one or more reply datagrams.</summary>
    Udp,

    /// <summary>A signed HTTPS request.</summary>
    Https,
}

/// <summary>The layout of a UDP datagram (API specification 5.2).</summary>
public enum UdpLayout
{
    /// <summary><c>SSN2</c>, the smallest datagram (about 80 bytes).</summary>
    Binary,

    /// <summary><c>SSN1</c>, a readable layout, for debugging.</summary>
    Text,
}

/// <summary>The status of an aircraft.</summary>
public static class AircraftStatus
{
    /// <summary>In the air.</summary>
    public const string Airborne = "AIRBORNE";

    /// <summary>On the ground.</summary>
    public const string Grounded = "GROUNDED";
}

/// <summary>The aircraft types of the SafeSky Network API (API specification 4.4 and 5.2).</summary>
public static class AircraftTypes
{
#pragma warning disable CS1591
    public const string Unknown = "UNKNOWN";
    public const string Glider = "GLIDER";
    public const string ParaGlider = "PARA_GLIDER";
    public const string HandGlider = "HAND_GLIDER";
    public const string Helicopter = "HELICOPTER";
    public const string Uav = "UAV";
    public const string Parachute = "PARACHUTE";
    public const string Motorplane = "MOTORPLANE";
    public const string Jet = "JET";
    public const string Airship = "AIRSHIP";
    public const string Balloon = "BALLOON";
    public const string Gyrocopter = "GYROCOPTER";
    public const string FlexWingTrikes = "FLEX_WING_TRIKES";
    public const string ParaMotor = "PARA_MOTOR";
    public const string ThreeAxesLightPlane = "THREE_AXES_LIGHT_PLANE";
    public const string Pav = "PAV";
    public const string Military = "MILITARY";
    public const string StaticObject = "STATIC_OBJECT";
    public const string Slackline = "SLACKLINE";
#pragma warning restore CS1591

    /// <summary>The aircraft types a client may send (specification 4.4): every type but <see cref="Military"/>,
    /// <see cref="StaticObject"/> and <see cref="Slackline"/>. A drone sends its position with <see cref="Uav"/>
    /// like any other aircraft.</summary>
    public static readonly IReadOnlyList<string> Sendable =
    [
        Unknown, Glider, ParaGlider, HandGlider, Helicopter, Uav, Parachute, Motorplane, Jet, Airship, Balloon,
        Gyrocopter, FlexWingTrikes, ParaMotor, ThreeAxesLightPlane, Pav,
    ];

    /// <summary>The frozen type codes of the UDP layouts (specification 5.2): the index is the code. A code never
    /// changes meaning.</summary>
    public static readonly IReadOnlyList<string> Codes =
    [
        Unknown, Glider, ParaGlider, HandGlider, Helicopter, Uav, Parachute, Motorplane, Jet, Airship, Balloon,
        Gyrocopter, FlexWingTrikes, ParaMotor, ThreeAxesLightPlane, Pav, Military, StaticObject, Slackline,
    ];

    /// <summary>The UDP code of a type name.</summary>
    public static int CodeOf(string aircraftType)
    {
        for (var i = 0; i < Codes.Count; i++)
            if (Codes[i] == aircraftType) return i;
        throw new ArgumentException($"unknown aircraft type {aircraftType}", nameof(aircraftType));
    }

    /// <summary>The type name of a UDP code, <c>UNKNOWN</c> for a code this version does not know.</summary>
    public static string NameOf(int code) => code >= 0 && code < Codes.Count ? Codes[code] : Unknown;
}

/// <summary>
/// One position of one aircraft.
/// Units: degrees for <see cref="Latitude"/>, <see cref="Longitude"/> and <see cref="Course"/> (true), metres above
/// mean sea level for <see cref="Altitude"/>, metres per second for <see cref="GroundSpeed"/> and
/// <see cref="VerticalRate"/>, metres for the accuracies. <see cref="LastUpdate"/> is the time of the fix in
/// seconds since the epoch (UTC); left empty, it is set when the position is sent. <see cref="Id"/> is your own
/// stable identifier for the aircraft, at most 20 characters, never personal data. <see cref="RfIds"/> lists at
/// most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).
/// </summary>
public sealed record Position
{
    /// <summary>Your own stable identifier for the aircraft: 1 to 20 printable ASCII characters, no spaces.</summary>
    public required string Id { get; init; }

    /// <summary>Decimal degrees, WGS 84.</summary>
    public required double Latitude { get; init; }

    /// <summary>Decimal degrees, WGS 84.</summary>
    public required double Longitude { get; init; }

    /// <summary>Metres above mean sea level (not above the ellipsoid).</summary>
    public required double Altitude { get; init; }

    /// <summary>Metres per second.</summary>
    public required double GroundSpeed { get; init; }

    /// <summary>Degrees, true.</summary>
    public required double Course { get; init; }

    /// <summary>One of <see cref="AircraftTypes.Sendable"/>.</summary>
    public required string AircraftType { get; init; }

    /// <summary><see cref="AircraftStatus.Airborne"/> (default) or <see cref="AircraftStatus.Grounded"/>.</summary>
    public string Status { get; init; } = AircraftStatus.Airborne;

    /// <summary>Time of the fix, seconds since the epoch, UTC. Null: now, when the position is sent.</summary>
    public long? LastUpdate { get; init; }

    /// <summary>Metres per second, positive when climbing.</summary>
    public double? VerticalRate { get; init; }

    /// <summary>Text shown to others, ASCII.</summary>
    public string? CallSign { get; init; }

    /// <summary>At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).</summary>
    public IReadOnlyList<string>? RfIds { get; init; }

    /// <summary>Horizontal accuracy, metres.</summary>
    public double? Accuracy { get; init; }

    /// <summary>Vertical accuracy, metres.</summary>
    public double? AltitudeAccuracy { get; init; }

    /// <summary>This position with <see cref="LastUpdate"/> set to now (whole seconds) when it was left empty.</summary>
    public Position Stamped() =>
        LastUpdate is not null ? this : this with { LastUpdate = DateTimeOffset.UtcNow.ToUnixTimeSeconds() };

    /// <summary>Checks what the library can check before sending. The API checks everything again.</summary>
    /// <exception cref="ArgumentException">The position cannot be sent as it is.</exception>
    public void Validate()
    {
        if (string.IsNullOrEmpty(Id) || Id.Length > 20 || Id.Any(c => c <= ' ' || c > '~'))
            throw new ArgumentException("id: 1 to 20 printable ASCII characters without spaces", nameof(Id));
        if (!(Latitude >= -90 && Latitude <= 90) || !(Longitude >= -180 && Longitude <= 180))
            throw new ArgumentException("latitude or longitude out of range", nameof(Latitude));
        if (AircraftType is null || !AircraftTypes.Sendable.Contains(AircraftType))
            throw new ArgumentException($"aircraft_type: one of {string.Join(", ", AircraftTypes.Sendable)}",
                nameof(AircraftType));
        if (Status != AircraftStatus.Airborne && Status != AircraftStatus.Grounded)
            throw new ArgumentException("status: AIRBORNE or GROUNDED", nameof(Status));
        if (RfIds is not null && RfIds.Count > 3)
            throw new ArgumentException("rf_ids: at most 3", nameof(RfIds));
        if (RfIds is not null && RfIds.Any(r => r is null || r.Any(c => c > '\u007f')))
            throw new ArgumentException("rf_ids: ASCII characters only", nameof(RfIds));
        if (CallSign is not null && CallSign.Any(c => c > '\u007f'))
            throw new ArgumentException("call_sign: ASCII characters only", nameof(CallSign));
    }

    /// <summary>The JSON object of the HTTPS layout (API specification 4.2), compact, ASCII.</summary>
    internal void WriteJson(JsonText w)
    {
        w.BeginObject();
        w.Name("id").String(Id);
        w.Name("latitude").Number(Latitude);
        w.Name("longitude").Number(Longitude);
        w.Name("altitude").Number(Altitude);
        w.Name("last_update");
        if (LastUpdate is { } t) w.Number(t); else w.Null();
        w.Name("ground_speed").Number(GroundSpeed);
        w.Name("course").Number(Course);
        w.Name("aircraft_type").String(AircraftType);
        w.Name("status").String(Status);
        if (VerticalRate is { } vr) w.Name("vertical_rate").Number(vr);
        if (CallSign is not null) w.Name("call_sign").String(CallSign);
        if (RfIds is not null)
        {
            w.Name("rf_ids").BeginArray();
            foreach (var rf in RfIds) w.String(rf);
            w.EndArray();
        }
        if (Accuracy is { } a) w.Name("accuracy").Number(a);
        if (AltitudeAccuracy is { } aa) w.Name("altitude_accuracy").Number(aa);
        w.EndObject();
    }
}

/// <summary>
/// One aircraft around you, or one advisory (an activity announced in an area, most often a drone operation,
/// specification 4.9). <see cref="Id"/> is the identifier the Network shows, never the sender's own id.
/// <see cref="Distance"/> is in metres from the point you asked about (absent for an area query). An advisory has
/// <see cref="TransponderType"/> <c>ADVISORY</c>, its position at the centre of the area, its altitude the maximum
/// altitude of the activity, and its <see cref="Advisory"/> (over HTTPS whole; over UDP its radius only, when the
/// reply carries it); the library returns advisories in the <c>Advisories</c> list of a result, never in
/// <c>Traffic</c>.
/// </summary>
public sealed record TrafficItem
{
    /// <summary>The identifier the Network shows for this aircraft.</summary>
    public required string Id { get; init; }

    /// <summary>Decimal degrees.</summary>
    public required double Latitude { get; init; }

    /// <summary>Decimal degrees.</summary>
    public required double Longitude { get; init; }

    /// <summary>Metres above mean sea level, when known.</summary>
    public int? Altitude { get; init; }

    /// <summary>Time of the position, seconds since the epoch, UTC.</summary>
    public long LastUpdate { get; init; }

    /// <summary>Metres per second, when known.</summary>
    public double? GroundSpeed { get; init; }

    /// <summary>Degrees, true, when known.</summary>
    public double? Course { get; init; }

    /// <summary>The aircraft type, see <see cref="AircraftTypes"/>.</summary>
    public string AircraftType { get; init; } = AircraftTypes.Unknown;

    /// <summary><see cref="AircraftStatus.Airborne"/> or <see cref="AircraftStatus.Grounded"/>.</summary>
    public string Status { get; init; } = AircraftStatus.Airborne;

    /// <summary>Metres per second, when known.</summary>
    public double? VerticalRate { get; init; }

    /// <summary>The call sign, when known.</summary>
    public string? CallSign { get; init; }

    /// <summary>How the aircraft is seen (for example FLARM or ADS-B), when known.</summary>
    public string? TransponderType { get; init; }

    /// <summary>Metres from the point you asked about; absent for an area query.</summary>
    public int? Distance { get; init; }

    /// <summary>The area an advisory announces: whole over HTTPS; over UDP its <see cref="Advisory.Radius"/> only
    /// (no remarks, no area), when the reply carries it. Null for an aircraft, and for an advisory whose UDP reply
    /// carries no radius.</summary>
    public Advisory? Advisory { get; init; }

    /// <summary>True when the item is an advisory rather than an aircraft (<see cref="TransponderType"/>
    /// <c>ADVISORY</c>, whatever the case).</summary>
    public bool IsAdvisory => string.Equals(TransponderType, AdvisoryTransponder, StringComparison.OrdinalIgnoreCase);

    internal const string AdvisoryTransponder = "ADVISORY";

    /// <summary>One shape for every answer: the aircraft of <paramref name="traffic"/>, and the advisories, those the
    /// API returned apart followed by any still among the aircraft (an older server, or a UDP reply).</summary>
    internal static (List<TrafficItem> Traffic, List<TrafficItem> Advisories) Split(IEnumerable<TrafficItem> traffic,
        IEnumerable<TrafficItem>? advisories)
    {
        var aircraft = new List<TrafficItem>();
        var all = advisories?.ToList() ?? [];
        foreach (var item in traffic)
        {
            if (item.IsAdvisory) all.Add(item);
            else aircraft.Add(item);
        }
        return (aircraft, all);
    }

    internal static TrafficItem FromJson(JsonElement d) => new()
    {
        Id = d.GetProperty("id").GetString() ?? "",
        Latitude = d.GetProperty("latitude").GetDouble(),
        Longitude = d.GetProperty("longitude").GetDouble(),
        Altitude = Json.OptInt(d, "altitude"),
        LastUpdate = Json.OptLong(d, "last_update") ?? 0,
        GroundSpeed = Json.OptDouble(d, "ground_speed"),
        Course = Json.OptDouble(d, "course"),
        AircraftType = Json.OptString(d, "aircraft_type") ?? AircraftTypes.Unknown,
        Status = Json.OptString(d, "status") ?? AircraftStatus.Airborne,
        VerticalRate = Json.OptDouble(d, "vertical_rate"),
        CallSign = Json.OptString(d, "call_sign"),
        TransponderType = Json.OptString(d, "transponder_type"),
        Distance = Json.OptInt(d, "distance"),
        Advisory = d.TryGetProperty("advisory", out var advisory) && advisory.ValueKind == JsonValueKind.Object
            ? Advisory.FromJson(advisory)
            : null,
    };
}

/// <summary>
/// The area an advisory announces (specification 4.9). <see cref="Radius"/> is in metres from the item's position: a
/// circle of this radius always holds the whole area. <see cref="Remarks"/> is the operator's free text, null when
/// none was given. <see cref="Area"/> is the outline as a GeoJSON geometry (a <c>Polygon</c> or a
/// <c>MultiPolygon</c>), null when the operator declared a point only. It comes whole over HTTPS. A UDP reply
/// carries the radius only, when it carries one: <see cref="Remarks"/> and <see cref="Area"/> are then null.
/// </summary>
public sealed record Advisory(int Radius, string? Remarks, JsonElement? Area)
{
    internal static Advisory FromJson(JsonElement d) => new(
        Json.OptInt(d, "radius") ?? 0,
        Json.OptString(d, "remarks"),
        d.TryGetProperty("area", out var area) && area.ValueKind == JsonValueKind.Object ? area.Clone() : null);
}

/// <summary>
/// Why the API refused a message: <see cref="Reason"/> is a stable key (specification 4.6), <see cref="Field"/>
/// names the offending field when there is one, <see cref="Message"/> explains it in plain words.
/// </summary>
/// <param name="Status">The HTTP status (400 for a refusal of the UDP text layout, which carries none).</param>
/// <param name="Reason">A stable key you can test in code, for example <c>units</c>.</param>
/// <param name="Field">The offending field, when there is one.</param>
/// <param name="Message">What is wrong, in plain words.</param>
public sealed record Refusal(int Status, string Reason, string? Field, string Message);

/// <summary>
/// The outcome of <see cref="SafeSkyNetworkClient.SendPositionAsync"/>.
/// <see cref="Accepted"/> is true when the API took the position, null when no answer came back over UDP (the
/// datagram or its reply was lost, or the API dropped a position sent too fast). <see cref="Skipped"/> is true
/// when the library did not send at all because the same aircraft was sent less than the minimum interval ago,
/// or a newer position of the same aircraft replaced this one while it waited; <see cref="Traffic"/> and
/// <see cref="Advisories"/> then repeat the last ones received for it. <see cref="Traffic"/> holds aircraft only;
/// <see cref="Advisories"/> holds the advisories around the position (specification 4.9), empty when there is none.
/// <see cref="Link"/> is the UDP link as the client sees it after this send (null over HTTPS).
/// </summary>
public sealed record SendResult(bool? Accepted, IReadOnlyList<TrafficItem> Traffic, IReadOnlyList<TrafficItem> Advisories,
    Transport Transport, bool Skipped, LinkStatus? Link = null);

/// <summary>One position of a batch the API refused, with its index in the list you sent.</summary>
/// <param name="Index">Index in the list given to <see cref="SafeSkyNetworkClient.SendPositionsAsync"/>.</param>
/// <param name="Id">The id of the position.</param>
/// <param name="Reason">A stable key, for example <c>cadence</c> or <c>units</c>.</param>
/// <param name="Field">The offending field, when there is one.</param>
/// <param name="Message">What is wrong, in plain words.</param>
public sealed record RefusedPosition(int Index, string? Id, string Reason, string? Field, string Message);

/// <summary>The outcome of <see cref="SafeSkyNetworkClient.SendPositionsAsync"/>: how many positions were kept, and
/// the refused ones with their index in the list you sent.</summary>
public sealed record BatchResult(int AcceptedCount, IReadOnlyList<RefusedPosition> Refused);

/// <summary>The outcome of <see cref="SafeSkyNetworkClient.GetTrafficAsync"/> and
/// <see cref="SafeSkyNetworkClient.GetTrafficInBoxAsync"/>: the aircraft (<see cref="Traffic"/>), the advisories in
/// the area (<see cref="Advisories"/>, specification 4.9, empty when there is none), and the limits the API applied
/// (for example <c>max_radius</c>).</summary>
public sealed record TrafficResult(IReadOnlyList<TrafficItem> Traffic, IReadOnlyList<TrafficItem> Advisories,
    IReadOnlyDictionary<string, JsonElement> Limits);
