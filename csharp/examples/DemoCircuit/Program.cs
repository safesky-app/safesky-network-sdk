// Flies a demo circuit against the SafeSky Network API sandbox.
//
// A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
// the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
// descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
// turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
// take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
//
//     export SAFESKY_NETWORK_KEY=ssn_test_...
//     dotnet run --project examples/DemoCircuit
//     dotnet run --project examples/DemoCircuit -- --fault knots       # see the check catch a wrong unit
//     dotnet run --project examples/DemoCircuit -- --lat 48.6 --lng 2.3 --elevation 90 --heading 70
//
// The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
// the check, and never lets them be used for a submission, which needs flights of your own integration (API
// specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
// a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
// aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.

using System.Globalization;
using SafeSky.Network;

const double EarthRadius = 6371000.0;
const double NoticeSeconds = 10; // the landing notice: GROUNDED positions after the landing, then nothing
const double ClimbRate = 3; // metres per second, up and down
const string CallSign = "DEMO"; // marks a demo flight for the technical check: scored, never used for a submission
const double TurnRate = 3 * Math.PI / 180; // a rate one turn, radians per second
// The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
// whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
// everywhere or nowhere.
double[][] route = [[0, 0], [2000, 0], [5500, -2500], [8000, 2500], [4500, 6000], [1500, 1500], [-1500, 1500], [-1500, 0], [0, 0]];
string[] faults = ["knots", "feet", "fpm", "ellipsoid", "jump", "new-id"];
var inv = CultureInfo.InvariantCulture;

string? key = Environment.GetEnvironmentVariable("SAFESKY_NETWORK_KEY");
double lat = 50.56814, lng = 4.435219, elevation = 160, heading = 250, height = 400, speed = 30, minutes = 16, interval = 1;
string id = "demo-circuit-1", type = "MOTORPLANE", fault = "", transport = "udp", layout = "binary";

string Usage = $$"""
    usage: DemoCircuit [--help] [--key KEY] [--lat LAT] [--lng LNG] [--elevation ELEVATION]
                       [--heading HEADING] [--height HEIGHT] [--speed SPEED] [--minutes MINUTES]
                       [--interval INTERVAL] [--id ID] [--type TYPE] [--fault FAULT]
                       [--transport {udp,https}] [--layout {binary,text}]

    Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,
    a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.

    options:
      --help                    show this help message and exit
      --key KEY                 a sandbox key, ssn_test_... (default: SAFESKY_NETWORK_KEY)
      --lat LAT                 airfield latitude, degrees (default: 50.56814, Baisy-Thy EBBY)
      --lng LNG                 airfield longitude, degrees (default: 4.435219)
      --elevation ELEVATION     airfield elevation, metres AMSL (above mean sea level) (default: 160)
      --heading HEADING         take off and landing heading, degrees true (default: 250)
      --height HEIGHT           height of the tour above the airfield, metres (default: 400)
      --speed SPEED             ground speed in the air, metres per second (default: 30)
      --minutes MINUTES         time in the air, the route scaled to it (default: 16)
      --interval INTERVAL       seconds between two positions, 1 at least (default: 1)
      --id ID                   your identifier for the aircraft (default: demo-circuit-1)
      --type TYPE               aircraft type, for example GLIDER or PARA_GLIDER (default: MOTORPLANE)
      --fault FAULT             reproduce one classic mistake: {{string.Join(", ", faults)}}
      --transport {udp,https}   udp, as an app on board sends; https for a desk test (default: udp)
      --layout {binary,text}    UDP layout (default: binary)
    """;

int Fail(string message)
{
    Console.Error.WriteLine(Usage.Split("\n\n")[0]);
    Console.Error.WriteLine($"DemoCircuit: error: {message}");
    return 2;
}

for (var i = 0; i < args.Length; i++)
{
    var name = args[i];
    if (name is "--help" or "-h")
    {
        Console.WriteLine(Usage);
        return 0;
    }
    if (i + 1 >= args.Length) return Fail($"argument {name}: expected one argument");
    var value = args[++i];
    bool Number(out double result) => double.TryParse(value, NumberStyles.Float, inv, out result);
    switch (name)
    {
        case "--key": key = value; break;
        case "--lat": if (!Number(out lat)) return Fail($"argument --lat: invalid float value: '{value}'"); break;
        case "--lng": if (!Number(out lng)) return Fail($"argument --lng: invalid float value: '{value}'"); break;
        case "--elevation": if (!Number(out elevation)) return Fail($"argument --elevation: invalid float value: '{value}'"); break;
        case "--heading": if (!Number(out heading)) return Fail($"argument --heading: invalid float value: '{value}'"); break;
        case "--height": if (!Number(out height)) return Fail($"argument --height: invalid float value: '{value}'"); break;
        case "--speed": if (!Number(out speed)) return Fail($"argument --speed: invalid float value: '{value}'"); break;
        case "--minutes": if (!Number(out minutes)) return Fail($"argument --minutes: invalid float value: '{value}'"); break;
        case "--interval": if (!Number(out interval)) return Fail($"argument --interval: invalid float value: '{value}'"); break;
        case "--id": id = value; break;
        case "--type": type = value; break;
        case "--fault":
            if (!faults.Contains(value)) return Fail($"argument --fault: invalid choice: '{value}' (choose from {string.Join(", ", faults.Select(f => $"'{f}'"))})");
            fault = value;
            break;
        case "--transport":
            if (value == "auto") return Fail("--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.");
            if (value is not ("udp" or "https")) return Fail($"argument --transport: invalid choice: '{value}' (choose from 'udp', 'https')");
            transport = value;
            break;
        case "--layout":
            if (value is not ("binary" or "text")) return Fail($"argument --layout: invalid choice: '{value}' (choose from 'binary', 'text')");
            layout = value;
            break;
        default: return Fail($"unrecognized arguments: {name}");
    }
}

if (string.IsNullOrEmpty(key) || !key.StartsWith("ssn_test_", StringComparison.Ordinal))
{
    Console.Error.WriteLine("Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.");
    return 2;
}
if (interval < 1)
{
    Console.Error.WriteLine("--interval: 1 second at least, the cadence the API accepts per aircraft.");
    return 2;
}
if (speed <= 0 || minutes <= 0)
{
    Console.Error.WriteLine("--speed and --minutes: above 0.");
    return 2;
}

// The point `distance` metres away from (lat, lng) on `bearing` degrees.
static (double Lat, double Lng) Destination(double lat, double lng, double bearing, double distance)
{
    double d = distance / EarthRadius, b = bearing * Math.PI / 180, p1 = lat * Math.PI / 180, l1 = lng * Math.PI / 180;
    var p2 = Math.Asin(Math.Sin(p1) * Math.Cos(d) + Math.Cos(p1) * Math.Sin(d) * Math.Cos(b));
    var l2 = l1 + Math.Atan2(Math.Sin(b) * Math.Sin(d) * Math.Cos(p1), Math.Cos(d) - Math.Sin(p1) * Math.Sin(p2));
    return (p2 * 180 / Math.PI, (l2 * 180 / Math.PI + 540) % 360 - 180);
}

// Initial bearing from the first point to the second, degrees clockwise from true north.
static double Bearing(double lat1, double lng1, double lat2, double lng2)
{
    double p1 = lat1 * Math.PI / 180, p2 = lat2 * Math.PI / 180, dl = (lng2 - lng1) * Math.PI / 180;
    double y = Math.Sin(dl) * Math.Cos(p2), x = Math.Cos(p1) * Math.Sin(p2) - Math.Sin(p1) * Math.Cos(p2) * Math.Cos(dl);
    return (Math.Atan2(y, x) * 180 / Math.PI + 360) % 360;
}

// The route flown at `speed` for about `airborneSeconds`: its length and the point (f, l) at a distance along it.
(double Length, Func<double, (double F, double L)> At) MakeRoute(double airborneSeconds, double speed)
{
    var legs = route.Skip(1).Select((v, i) =>
    {
        double df = v[0] - route[i][0], dl = v[1] - route[i][1];
        var len = double.Hypot(df, dl);
        return (Len: len, U: (F: df / len, L: dl / len));
    }).ToArray();
    // The signed turn at each inner point, left positive.
    var turns = legs.Skip(1).Select((b, i) =>
    {
        var a = legs[i].U;
        return Math.Atan2(a.F * b.U.L - a.L * b.U.F, a.F * b.U.F + a.L * b.U.L);
    }).ToArray();
    double Half(int i) => i >= 0 && i < turns.Length ? Math.Tan(Math.Abs(turns[i]) / 2) : 0;
    var P = legs.Sum(g => g.Len);
    var G = turns.Sum(d => 2 * Math.Tan(Math.Abs(d) / 2) - Math.Abs(d));
    var F = legs.Select((g, i) => g.Len / (Half(i - 1) + Half(i))).Min();
    // Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
    // otherwise the largest radius they hold.
    double want = airborneSeconds * speed, r0 = speed / TurnRate;
    double k = (want + r0 * G) / P, R = r0;
    if (r0 > k * F) { k = want / (P - F * G); R = k * F; }
    var segs = new List<Segment>();
    (double F, double L) cursor = (0, 0);
    for (var i = 0; i < legs.Length; i++)
    {
        var a = legs[i].U;
        double vF = route[i + 1][0] * k, vL = route[i + 1][1] * k, t = R * Half(i);
        (double F, double L) t1 = (vF - a.F * t, vL - a.L * t);
        segs.Add(new Segment(double.Hypot(t1.F - cursor.F, t1.L - cursor.L), Arc: false, From: cursor, U: a));
        if (i == turns.Length) break;
        var d = turns[i];
        double sign = Math.Sign(d);
        var b = legs[i + 1].U;
        (double F, double L) c = (t1.F - sign * a.L * R, t1.L + sign * a.F * R);
        segs.Add(new Segment(R * Math.Abs(d), Arc: true, C: c, Start: Math.Atan2(t1.L - c.L, t1.F - c.F), Sign: sign));
        cursor = (vF + b.F * t, vL + b.L * t);
    }
    var length = segs.Sum(g => g.Len);
    (double F, double L) At(double s)
    {
        for (var n = 0; n < segs.Count; n++)
        {
            var g = segs[n];
            if (s <= g.Len || n == segs.Count - 1)
            {
                if (!g.Arc) return (g.From.F + g.U.F * s, g.From.L + g.U.L * s);
                var th = g.Start + g.Sign * s / R;
                return (g.C.F + R * Math.Cos(th), g.C.L + R * Math.Sin(th));
            }
            s -= g.Len;
        }
        return (0, 0);
    }
    return (length, At);
}

// The flight as a function of the time since the first position, in seconds: what the aircraft reports before any
// fault. It takes off from the airfield, flies the route and lands where it took off.
var (routeLength, routeAt) = MakeRoute(minutes * 60, speed);
var airborne = routeLength / speed;
var climb = height / ClimbRate;
// Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
var total = airborne + NoticeSeconds;
(double Lat, double Lng) At(double tau)
{
    var (f, l) = routeAt(Math.Min(routeLength, speed * tau));
    return Destination(lat, lng, heading - Math.Atan2(l, f) * 180 / Math.PI, double.Hypot(f, l));
}

Sample SampleAt(double t)
{
    if (t > airborne)
        return new Sample(lat, lng, elevation, 0, 0, 0, AircraftStatus.Grounded, null);
    var tau = t;
    var (pLat, pLng) = At(tau);
    // The course looks one second ahead, or one second back at the end of the route.
    var ((fromLat, fromLng), (toLat, toLng)) = tau + 1 <= airborne ? ((pLat, pLng), At(tau + 1)) : (At(tau - 1), (pLat, pLng));
    var altitude = tau < climb ? elevation + ClimbRate * tau
        : tau > airborne - climb ? elevation + ClimbRate * (airborne - tau)
        : elevation + height;
    var verticalRate = tau < climb ? ClimbRate : tau > airborne - climb ? -ClimbRate : 0;
    return new Sample(pLat, pLng, altitude, speed, Bearing(fromLat, fromLng, toLat, toLng), verticalRate, AircraftStatus.Airborne, tau);
}

// One classic mistake, applied to what the aircraft reports (API specification 4.7).
(Sample Sample, string Id) ApplyFault(Sample p, double t)
{
    var outId = id;
    if (fault == "knots") p = p with { GroundSpeed = p.GroundSpeed * 1.944 };
    if (fault == "feet") p = p with { Altitude = p.Altitude * 3.281 };
    if (fault == "ellipsoid") p = p with { Altitude = p.Altitude + 45 };
    if (fault == "fpm") p = p with { VerticalRate = p.VerticalRate * 196.85 };
    if (fault == "jump" && p.AirborneSeconds is double tau && tau > 0 && Math.Round(tau) % 120 == 0)
    {
        var (jLat, jLng) = Destination(p.Latitude, p.Longitude, 90, 2000);
        p = p with { Latitude = jLat, Longitude = jLng };
    }
    // A device that regenerates its id halfway keeps the new one until it is switched off.
    if (fault == "new-id" && t > airborne / 2) outId = $"{id}-2";
    return (p, outId);
}

// Every position goes over the chosen transport: UDP, as an app on board sends, or HTTPS for a desk test.
var chosenTransport = transport == "https" ? Transport.Https : Transport.Udp;

var startedAt = DateTimeOffset.UtcNow;
var sent = 0;
await using (var client = new SafeSkyNetworkClient(key, new SafeSkyNetworkClientOptions
             {
                 Transport = chosenTransport,
                 UdpLayout = layout == "binary" ? UdpLayout.Binary : UdpLayout.Text,
             }))
{
    var over = transport.ToUpperInvariant() + (transport != "https" ? $" ({layout})" : "");
    var withFault = fault.Length > 0 ? $", with the fault \"{fault}\"" : "";
    Console.WriteLine(string.Create(inv,
        $"Flying {Math.Round(airborne / 60)} minutes from {lat}, {lng} ({elevation} m) as {id} over {over}{withFault}."));
    for (var step = 0; ; step++)
    {
        var t = step * interval;
        if (t > total) break;
        var (p, pId) = ApplyFault(SampleAt(t), t);
        var position = new Position
        {
            Id = pId, Latitude = p.Latitude, Longitude = p.Longitude, Altitude = Math.Round(p.Altitude),
            GroundSpeed = Math.Round(p.GroundSpeed, 1), Course = Math.Round(p.Course, 1), AircraftType = type,
            Status = p.Status, VerticalRate = Math.Round(p.VerticalRate, 1), CallSign = CallSign,
            LastUpdate = DateTimeOffset.UtcNow.ToUnixTimeSeconds(),
        };
        SendResult result;
        try
        {
            result = await client.SendPositionAsync(position, chosenTransport);
        }
        catch (RefusedException e)
        {
            Console.Error.WriteLine($"Refused: {e.Reason} ({e.Field}): {e.Refusal.Message}");
            return 1;
        }
        catch (ArgumentException e)
        {
            Console.Error.WriteLine($"Not sent: {e.Message}");
            return 1;
        }
        sent++;
        var nearest = result.Traffic.Where(a => a.Distance is not null).MinBy(a => a.Distance);
        var state = result.Accepted is null
            ? $"no answer (link {result.Link?.State.ToString().ToLowerInvariant() ?? "unknown"})"
            : $"{result.Traffic.Count} aircraft around";
        if (nearest is not null)
            state += string.Create(inv, $", nearest {(string.IsNullOrEmpty(nearest.CallSign) ? nearest.Id : nearest.CallSign)} at {nearest.Distance / 1000.0:0.0} km");
        Console.WriteLine(string.Create(inv,
            $"{DateTime.Now:HH:mm:ss} {position.Status.ToLowerInvariant(),-8} {position.Latitude:0.00000} {position.Longitude:0.00000} {position.Altitude:0} m {state}"));
        // Stay on the planned clock, whatever a request took.
        var wait = startedAt.AddSeconds((step + 1) * interval) - DateTimeOffset.UtcNow;
        if (wait > TimeSpan.Zero) await Task.Delay(wait);
    }
}
Console.WriteLine($"Landed after {sent} positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.");
return 0;

// What the aircraft reports at one instant, before any fault. AirborneSeconds is null on the ground.
sealed record Sample(double Latitude, double Longitude, double Altitude, double GroundSpeed, double Course,
    double VerticalRate, string Status, double? AirborneSeconds);

// One piece of the route as flown: a line from a point along a direction, or an arc around a centre from a start
// angle in radians, Sign 1 turning left and -1 turning right.
sealed record Segment(double Len, bool Arc, (double F, double L) From = default, (double F, double L) U = default,
    (double F, double L) C = default, double Start = 0, double Sign = 0);
