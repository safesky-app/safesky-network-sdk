using System.Globalization;
using System.Text;
using System.Text.Json;

namespace SafeSky.Network;

/// <summary>
/// A small compact JSON writer whose output matches the reference implementation byte for byte: no spaces,
/// ASCII only (other characters escaped as <c>\uXXXX</c>), integral numbers written without a decimal part,
/// other numbers in their shortest round trip form.
/// </summary>
internal sealed class JsonText
{
    private readonly StringBuilder _sb = new();
    private readonly Stack<bool> _first = new();
    private bool _afterName;

    public override string ToString() => _sb.ToString();

    public byte[] ToBytes() => Encoding.ASCII.GetBytes(_sb.ToString());

    private void Separator()
    {
        if (_afterName)
        {
            _afterName = false;
            return;
        }
        if (_first.Count == 0) return;
        if (_first.Peek()) { _first.Pop(); _first.Push(false); }
        else _sb.Append(',');
    }

    public JsonText BeginObject() { Separator(); _sb.Append('{'); _first.Push(true); return this; }
    public JsonText EndObject() { _first.Pop(); _sb.Append('}'); return this; }
    public JsonText BeginArray() { Separator(); _sb.Append('['); _first.Push(true); return this; }
    public JsonText EndArray() { _first.Pop(); _sb.Append(']'); return this; }

    public JsonText Name(string name)
    {
        Separator();
        AppendString(_sb, name);
        _sb.Append(':');
        _afterName = true;
        return this;
    }

    public JsonText String(string? value)
    {
        Separator();
        if (value is null) _sb.Append("null"); else AppendString(_sb, value);
        return this;
    }

    public JsonText Number(double value) { Separator(); _sb.Append(FormatNumber(value)); return this; }
    public JsonText Number(long value) { Separator(); _sb.Append(value.ToString(CultureInfo.InvariantCulture)); return this; }
    public JsonText Null() { Separator(); _sb.Append("null"); return this; }

    /// <summary>A number as the reference writes it: <c>450</c> for 450.0, <c>-1.5</c>, <c>1e-05</c>.</summary>
    internal static string FormatNumber(double x)
    {
        if (double.IsNaN(x) || double.IsInfinity(x))
            throw new ArgumentException("numbers must be finite");
        if (x == 0) return "0"; // also -0.0, written 0 like an integer
        if (x == Math.Floor(x)) return x.ToString("F0", CultureInfo.InvariantCulture);
        return x.ToString("R", CultureInfo.InvariantCulture).Replace('E', 'e');
    }

    private static void AppendString(StringBuilder sb, string s)
    {
        sb.Append('"');
        foreach (var c in s)
        {
            switch (c)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                case '\b': sb.Append("\\b"); break;
                case '\f': sb.Append("\\f"); break;
                default:
                    if (c < ' ' || c > '~') sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                    else sb.Append(c);
                    break;
            }
        }
        sb.Append('"');
    }
}

/// <summary>Tolerant readers of optional JSON members.</summary>
internal static class Json
{
    private static bool Present(JsonElement d, string name, out JsonElement value)
    {
        if (d.ValueKind == JsonValueKind.Object && d.TryGetProperty(name, out value)
            && value.ValueKind != JsonValueKind.Null)
            return true;
        value = default;
        return false;
    }

    internal static string? OptString(JsonElement d, string name) =>
        Present(d, name, out var v) ? (v.ValueKind == JsonValueKind.String ? v.GetString() : v.GetRawText()) : null;

    internal static double? OptDouble(JsonElement d, string name) =>
        Present(d, name, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetDouble() : null;

    internal static long? OptLong(JsonElement d, string name) =>
        Present(d, name, out var v) && v.ValueKind == JsonValueKind.Number
            ? (v.TryGetInt64(out var l) ? l : (long)Math.Round(v.GetDouble()))
            : null;

    internal static int? OptInt(JsonElement d, string name) =>
        OptLong(d, name) is { } l ? (int)Math.Clamp(l, int.MinValue, int.MaxValue) : null;

    internal static double? AsDouble(JsonElement v) => v.ValueKind == JsonValueKind.Number ? v.GetDouble() : null;

    internal static long? AsLong(JsonElement v) =>
        v.ValueKind == JsonValueKind.Number ? (v.TryGetInt64(out var l) ? l : (long)Math.Round(v.GetDouble())) : null;

    internal static string? AsString(JsonElement v) =>
        v.ValueKind switch
        {
            JsonValueKind.String => v.GetString(),
            JsonValueKind.Null or JsonValueKind.Undefined => null,
            _ => v.GetRawText(),
        };
}
