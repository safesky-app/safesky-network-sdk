// The tests of the SafeSky Network API library: the shared test vectors, then the client against local stand ins.
//
//     dotnet run --project tests            every test
//     dotnet run --project tests -- udp     the tests whose name contains "udp"
//
// Exits with 0 when every test passed, 1 otherwise.

using SafeSky.Network.Tests;

using var client = new ClientTests();
var tests = VectorTests.All().Concat(UnitsTests.All()).Concat(client.All()).Concat(LinkTests.All());
return await Runner.RunAsync(tests, args.Length > 0 ? args[0] : null);
