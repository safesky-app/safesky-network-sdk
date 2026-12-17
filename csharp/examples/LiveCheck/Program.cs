// Checks the library against the SafeSky Network API sandbox, one line per step.
//
//     dotnet run --project examples/LiveCheck -- ssn_test_...
//     SAFESKY_NETWORK_KEY=ssn_test_... dotnet run --project examples/LiveCheck
//
// Every step runs and prints one line. Exits with 0 when every step behaved as expected, 1 when any did not, 2
// without a sandbox key.

using System.Text.Json;
using SafeSky.Network;

const string Lang = "csharp";
const string CallSign = "SDKTEST";

var key = args.Length > 0 ? args[0] : Environment.GetEnvironmentVariable("SAFESKY_NETWORK_KEY");
if (string.IsNullOrEmpty(key) || !key.StartsWith("ssn_test_", StringComparison.Ordinal))
{
    Console.Error.WriteLine("Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.");
    return 2;
}

static Position Pos(string id, double latitude = 50.8798, double altitude = 450) => new()
{
    Id = id, Latitude = latitude, Longitude = 4.7005, Altitude = altitude, GroundSpeed = 42, Course = 90,
    AircraftType = AircraftTypes.Motorplane, CallSign = CallSign,
};

var failures = 0;

void Line(string step, string text) => Console.WriteLine($"{step}: {text}");

void Unexpected(string step, string text)
{
    failures++;
    Console.WriteLine($"{step}: UNEXPECTED {text}");
}

async Task Step(string step, Func<Task> body)
{
    try
    {
        await body();
    }
    catch (Exception e)
    {
        Unexpected(step, $"{e.GetType().Name}: {e.Message}");
    }
}

await using var client = new SafeSkyNetworkClient(key);
await using var textClient = new SafeSkyNetworkClient(key, new SafeSkyNetworkClientOptions { UdpLayout = UdpLayout.Text });

await Step("health", async () =>
{
    var health = await client.HealthAsync();
    Line("health", JsonSerializer.Serialize(health));
});

await Step("udp binary", async () =>
{
    var r = await client.SendPositionAsync(Pos($"{Lang}-udp-bin"));
    if (r.Accepted != true) Unexpected("udp binary", $"accepted={r.Accepted?.ToString() ?? "null (no answer)"}");
    else Line("udp binary", $"accepted, {r.Traffic.Count} aircraft");
});

await Step("udp text", async () =>
{
    var r = await textClient.SendPositionAsync(Pos($"{Lang}-udp-txt", latitude: 50.8801));
    if (r.Accepted != true) Unexpected("udp text", $"accepted={r.Accepted?.ToString() ?? "null (no answer)"}");
    else Line("udp text", $"accepted, {r.Traffic.Count} aircraft");
});

await Step("https", async () =>
{
    var r = await client.SendPositionAsync(Pos($"{Lang}-https", latitude: 50.8805), Transport.Https, radius: 5000);
    if (r.Accepted != true) Unexpected("https", $"accepted={r.Accepted}");
    else Line("https", $"accepted, {r.Traffic.Count} aircraft; call signs {string.Join(", ", r.Traffic.Take(5).Select(t => t.CallSign ?? "-"))}");
});

await Step("batch", async () =>
{
    var b = await client.SendPositionsAsync(Enumerable.Range(0, 3).Select(i => Pos($"{Lang}-fleet-{i}", latitude: 50.880 + i / 1000.0)));
    if (b.AcceptedCount != 3 || b.Refused.Count != 0)
        Unexpected("batch", $"{b.AcceptedCount} accepted, {b.Refused.Count} refused: {string.Join("; ", b.Refused)}");
    else Line("batch", "3 accepted, 0 refused");
});

Line("wait", "3 seconds");
await Task.Delay(TimeSpan.FromSeconds(3));

await Step("traffic around", async () =>
{
    var tr = await client.GetTrafficAsync(50.8798, 4.7005, 3000);
    var ours = tr.Traffic.Count(t => t.CallSign == CallSign);
    Line("traffic around", $"{tr.Traffic.Count} aircraft, {ours} with call sign {CallSign}, limits {JsonSerializer.Serialize(tr.Limits)}");
});

await Step("box", async () =>
{
    var box = await client.GetTrafficInBoxAsync(50.5, 4.0, 51.0, 4.9);
    Line("box", $"{box.Traffic.Count} aircraft, limits {JsonSerializer.Serialize(box.Limits)}");
});

await Step("refusal over https", async () =>
{
    try
    {
        await client.SendPositionAsync(Pos($"{Lang}-refused-https", altitude: 99999), Transport.Https);
        Unexpected("refusal over https", "no exception");
    }
    catch (RefusedException e) when (e.Reason == "units")
    {
        Line("refusal over https", $"{e.Status} {e.Reason} {e.Field}");
    }
});

await Step("refusal over udp", async () =>
{
    try
    {
        var r = await client.SendPositionAsync(Pos($"{Lang}-refused-udp", altitude: 20000));
        Unexpected("refusal over udp", $"no exception, accepted={r.Accepted?.ToString() ?? "null (no answer)"}");
    }
    catch (RefusedException e) when (e.Reason == "units")
    {
        Line("refusal over udp", $"{e.Status} {e.Reason} {e.Field}");
    }
});

Console.WriteLine(failures == 0 ? "live check: every step as expected" : $"live check: {failures} unexpected");
return failures == 0 ? 0 : 1;
