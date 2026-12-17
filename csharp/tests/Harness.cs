using System.Diagnostics;

namespace SafeSky.Network.Tests;

/// <summary>A failed assertion.</summary>
public sealed class AssertionFailed(string message) : Exception(message);

/// <summary>A small assertion harness: no test framework is needed, so the tests restore without any package.</summary>
public static class Assert
{
    public static void Equal<T>(T expected, T actual, string? what = null)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
            throw new AssertionFailed($"{what ?? "value"}: expected <{expected}>, got <{actual}>");
    }

    public static void SequenceEqual<T>(IEnumerable<T> expected, IEnumerable<T> actual, string? what = null)
    {
        var e = expected.ToList();
        var a = actual.ToList();
        if (!e.SequenceEqual(a))
            throw new AssertionFailed($"{what ?? "sequence"}: expected [{string.Join(", ", e)}], got [{string.Join(", ", a)}]");
    }

    public static void True(bool condition, string what)
    {
        if (!condition) throw new AssertionFailed($"expected true: {what}");
    }

    public static void False(bool condition, string what)
    {
        if (condition) throw new AssertionFailed($"expected false: {what}");
    }

    public static T Throws<T>(Action action, string? what = null) where T : Exception
    {
        try
        {
            action();
        }
        catch (T e)
        {
            return e;
        }
        catch (Exception e)
        {
            throw new AssertionFailed($"{what ?? "call"}: expected {typeof(T).Name}, got {e.GetType().Name}: {e.Message}");
        }
        throw new AssertionFailed($"{what ?? "call"}: expected {typeof(T).Name}, nothing was thrown");
    }

    public static async Task<T> ThrowsAsync<T>(Func<Task> action, string? what = null) where T : Exception
    {
        try
        {
            await action();
        }
        catch (T e)
        {
            return e;
        }
        catch (Exception e)
        {
            throw new AssertionFailed($"{what ?? "call"}: expected {typeof(T).Name}, got {e.GetType().Name}: {e.Message}");
        }
        throw new AssertionFailed($"{what ?? "call"}: expected {typeof(T).Name}, nothing was thrown");
    }
}

/// <summary>Runs named tests one after the other and reports each one.</summary>
public static class Runner
{
    public static async Task<int> RunAsync(IEnumerable<(string Name, Func<Task> Test)> tests, string? filter)
    {
        int passed = 0, failed = 0;
        var watch = Stopwatch.StartNew();
        foreach (var (name, test) in tests)
        {
            if (filter is not null && !name.Contains(filter, StringComparison.OrdinalIgnoreCase)) continue;
            var started = Stopwatch.GetTimestamp();
            try
            {
                await test();
                passed++;
                Console.WriteLine($"PASS {name} ({Stopwatch.GetElapsedTime(started).TotalMilliseconds:0} ms)");
            }
            catch (Exception e)
            {
                failed++;
                Console.WriteLine($"FAIL {name}: {(e is AssertionFailed ? e.Message : e.ToString())}");
            }
        }
        Console.WriteLine();
        Console.WriteLine($"{passed} passed, {failed} failed, {passed + failed} tests in {watch.Elapsed.TotalSeconds:0.0} s");
        return failed == 0 && passed > 0 ? 0 : 1;
    }
}
