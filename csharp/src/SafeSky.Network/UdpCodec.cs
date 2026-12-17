using System.Buffers.Binary;
using System.Globalization;
using System.Text;
using System.Text.Json;

namespace SafeSky.Network;

/// <summary>One reply datagram: part <see cref="Index"/> of <see cref="Total"/> with its aircraft, or a refusal.</summary>
internal sealed class Reply
{
    public int Index { get; init; } = 1;
    public int Total { get; init; } = 1;
    public IReadOnlyList<TrafficItem> Items { get; init; } = [];
    public Refusal? Refusal { get; init; }
}

/// <summary>
/// The two UDP layouts (API specification 5.2).
/// Text, <c>SSN1</c>: one ASCII header line <c>SSN1 &lt;kid&gt; &lt;signature&gt;</c>, then the position as a
/// positional JSON array. Binary, <c>SSN2</c>: <c>"SSN2" | kid (16 bytes) | signature (16 bytes) | payload</c>,
/// big endian, one byte lengths. The reference implementation is <c>BinaryUdpCodec</c> and <c>TextUdpCodec</c> in
/// the API; the shared test vectors keep the two in agreement.
/// </summary>
internal static class UdpCodec
{
    internal static readonly byte[] TextPrefix = "SSN1"u8.ToArray();
    internal static readonly byte[] BinaryPrefix = "SSN2"u8.ToArray();
    internal const byte ReplyTraffic = 0x01;
    internal const byte ReplyRefusal = 0x02;

    internal const int FlagCallSign = 0x01;
    internal const int FlagVerticalRate = 0x02;
    internal const int FlagAccuracy = 0x04;
    internal const int FlagAltitudeAccuracy = 0x08;
    internal const int ReplyFlagDistance = 0x04;
    internal const int ReplyFlagTransponder = 0x08;
    internal const int ReplyFlagAdvisoryRadius = 0x10;
    internal const int RfIdsShift = 4;

    /// <summary>Rounds half up, as Java's Math.round does (not to even).</summary>
    internal static long Round(double x) => (long)Math.Floor(x + 0.5);

    // ------------------------------------------------------------ positions

    internal static byte[] TextPayload(Position p)
    {
        var w = new JsonText();
        w.BeginArray();
        w.String(p.Id);
        w.Number(p.Latitude);
        w.Number(p.Longitude);
        w.Number(p.Altitude);
        w.Number(p.LastUpdate ?? throw new ArgumentException("last_update: stamp the position first"));
        w.Number(p.GroundSpeed);
        w.Number(p.Course);
        w.Number(AircraftTypes.CodeOf(p.AircraftType));
        w.String(p.Status == AircraftStatus.Grounded ? "G" : "A");
        // Trailing optional elements (9 to 11) are left out.
        var count = p.RfIds is not null ? 12 : p.CallSign is not null ? 11 : p.VerticalRate is not null ? 10 : 9;
        if (count > 9)
        {
            if (p.VerticalRate is { } vr) w.Number(vr); else w.Null();
        }
        if (count > 10) w.String(p.CallSign);
        if (count > 11)
        {
            w.BeginArray();
            foreach (var rf in p.RfIds!) w.String(rf);
            w.EndArray();
        }
        w.EndArray();
        return w.ToBytes();
    }

    internal static byte[] BinaryPayload(Position p)
    {
        var ident = Ascii(p.Id, "id");
        var callSign = p.CallSign is null ? null : Ascii(p.CallSign, "call_sign");
        var rfIds = (p.RfIds ?? []).Take(3).Select(r => Ascii(r, "rf_ids")).ToList();
        var flags = (callSign is not null ? FlagCallSign : 0)
                    | (p.VerticalRate is not null ? FlagVerticalRate : 0)
                    | (p.Accuracy is not null ? FlagAccuracy : 0)
                    | (p.AltitudeAccuracy is not null ? FlagAltitudeAccuracy : 0)
                    | (rfIds.Count << RfIdsShift);
        var lastUpdate = p.LastUpdate ?? throw new ArgumentException("last_update: stamp the position first");
        var o = new List<byte>(96) { (byte)flags, (byte)ident.Length };
        o.AddRange(ident);
        Int32(o, Round(p.Latitude * 1e7), "latitude");
        Int32(o, Round(p.Longitude * 1e7), "longitude");
        Int16(o, Round(p.Altitude), "altitude");
        UInt32(o, (uint)(lastUpdate & 0xFFFFFFFF));
        UInt16(o, Round(p.GroundSpeed * 10), "ground_speed");
        UInt16(o, Round(p.Course * 10), "course");
        o.Add((byte)AircraftTypes.CodeOf(p.AircraftType));
        o.Add(p.Status == AircraftStatus.Grounded ? (byte)0 : (byte)1);
        if (p.VerticalRate is { } vr) Int16(o, Round(vr * 10), "vertical_rate");
        if (p.Accuracy is { } a) UInt16(o, Round(a), "accuracy");
        if (p.AltitudeAccuracy is { } aa) UInt16(o, Round(aa), "altitude_accuracy");
        if (callSign is not null) { o.Add((byte)callSign.Length); o.AddRange(callSign); }
        foreach (var rf in rfIds) { o.Add((byte)rf.Length); o.AddRange(rf); }
        return o.ToArray();
    }

    internal static byte[] TextDatagram(string kid, byte[] udpKey, Position p)
    {
        var payload = TextPayload(p);
        var signature = SsHmac.SignUdp(udpKey, payload);
        var header = Encoding.ASCII.GetBytes($"SSN1 {kid} {SsHmac.Base64Url(signature)}\n");
        return [.. header, .. payload];
    }

    internal static byte[] BinaryDatagram(byte[] kidBytes, byte[] udpKey, Position p)
    {
        var payload = BinaryPayload(p);
        var signature = SsHmac.SignUdp(udpKey, payload);
        return [.. BinaryPrefix, .. kidBytes, .. signature, .. payload];
    }

    internal static byte[] TextDatagram(string apiKey, Position p) =>
        TextDatagram(SsHmac.DeriveKid(apiKey), SsHmac.DeriveKey(apiKey, SsHmac.InfoUdp), p);

    internal static byte[] BinaryDatagram(string apiKey, Position p) =>
        BinaryDatagram(SsHmac.KidBytes(apiKey), SsHmac.DeriveKey(apiKey, SsHmac.InfoUdp), p);

    private static byte[] Ascii(string s, string field)
    {
        if (s.Any(c => c > '\u007f')) throw new ArgumentException($"{field}: ASCII characters only");
        var b = Encoding.ASCII.GetBytes(s);
        if (b.Length > 255) throw new ArgumentException($"{field}: at most 255 characters in the binary layout");
        return b;
    }

    private static void Int32(List<byte> o, long v, string field)
    {
        if (v < int.MinValue || v > int.MaxValue) throw OutOfRange(field);
        Span<byte> b = stackalloc byte[4];
        BinaryPrimitives.WriteInt32BigEndian(b, (int)v);
        o.AddRange(b);
    }

    private static void UInt32(List<byte> o, uint v)
    {
        Span<byte> b = stackalloc byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(b, v);
        o.AddRange(b);
    }

    private static void Int16(List<byte> o, long v, string field)
    {
        if (v < short.MinValue || v > short.MaxValue) throw OutOfRange(field);
        Span<byte> b = stackalloc byte[2];
        BinaryPrimitives.WriteInt16BigEndian(b, (short)v);
        o.AddRange(b);
    }

    private static void UInt16(List<byte> o, long v, string field)
    {
        if (v < 0 || v > ushort.MaxValue) throw OutOfRange(field);
        Span<byte> b = stackalloc byte[2];
        BinaryPrimitives.WriteUInt16BigEndian(b, (ushort)v);
        o.AddRange(b);
    }

    private static ArgumentException OutOfRange(string field) =>
        new($"{field}: out of the range the binary UDP layout can carry");

    // ------------------------------------------------------------ replies

    private static TrafficItem ItemFromRow(JsonElement row)
    {
        var r = row.EnumerateArray().ToList();
        JsonElement At(int i) => i < r.Count ? r[i] : default;
        return new TrafficItem
        {
            Id = Json.AsString(At(0)) ?? "",
            Latitude = Json.AsDouble(At(1)) ?? 0,
            Longitude = Json.AsDouble(At(2)) ?? 0,
            Altitude = Json.AsLong(At(3)) is { } alt ? (int)alt : null,
            LastUpdate = Json.AsLong(At(4)) ?? 0,
            GroundSpeed = Json.AsDouble(At(5)),
            Course = Json.AsDouble(At(6)),
            AircraftType = AircraftTypes.NameOf((int)(Json.AsLong(At(7)) ?? 0)),
            Status = Json.AsString(At(8)) == "G" ? AircraftStatus.Grounded : AircraftStatus.Airborne,
            VerticalRate = Json.AsDouble(At(9)),
            CallSign = Json.AsString(At(10)),
            TransponderType = Json.AsString(At(11)),
            Distance = Json.AsLong(At(12)) is { } d ? (int)d : null,
            // A fourteenth element is an advisory's radius in metres (specification 4.9, 5.2).
            Advisory = Json.AsLong(At(13)) is { } radius ? new Advisory((int)Math.Clamp(radius, 0, int.MaxValue), null, null) : null,
        };
    }

    internal static Reply DecodeTextReply(byte[] data)
    {
        var newline = Array.IndexOf(data, (byte)'\n');
        var head = Encoding.ASCII.GetString(data, 0, newline < 0 ? data.Length : newline);
        var body = newline < 0 ? "" : Encoding.UTF8.GetString(data, newline + 1, data.Length - newline - 1);
        var parts = head.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length >= 2 && parts[1] == "ERR")
        {
            using var doc = JsonDocument.Parse(body);
            var d = doc.RootElement;
            return new Reply
            {
                Refusal = new Refusal((int)(Json.OptLong(d, "status") ?? 400), Json.OptString(d, "reason") ?? "",
                    Json.OptString(d, "field"), Json.OptString(d, "message") ?? ""),
            };
        }
        if (parts.Length < 3 || parts[1] != "OK") throw new FormatException("not a text reply");
        var fraction = parts[2].Split('/');
        if (fraction.Length != 2) throw new FormatException("not a text reply");
        var items = new List<TrafficItem>();
        if (!string.IsNullOrWhiteSpace(body))
        {
            using var doc = JsonDocument.Parse(body);
            foreach (var row in doc.RootElement.EnumerateArray()) items.Add(ItemFromRow(row));
        }
        return new Reply
        {
            Index = int.Parse(fraction[0], CultureInfo.InvariantCulture),
            Total = int.Parse(fraction[1], CultureInfo.InvariantCulture),
            Items = items,
        };
    }

    private static string ReadString(byte[] b, ref int o)
    {
        int n = b[o];
        if (o + 1 + n > b.Length) throw new FormatException("truncated reply");
        var s = Encoding.ASCII.GetString(b, o + 1, n);
        o += 1 + n;
        return s;
    }

    internal static Reply DecodeBinaryReply(byte[] data)
    {
        if (data.Length < 5 || !data.AsSpan(0, 4).SequenceEqual(BinaryPrefix))
            throw new FormatException("not a binary reply");
        var kind = data[4];
        if (kind == ReplyRefusal)
        {
            var status = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(5));
            var o = 7;
            var reason = ReadString(data, ref o);
            var field = ReadString(data, ref o);
            var length = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(o));
            var message = Encoding.UTF8.GetString(data, o + 2, Math.Min(length, data.Length - o - 2));
            return new Reply { Refusal = new Refusal(status, reason, field.Length == 0 ? null : field, message) };
        }
        if (kind != ReplyTraffic) throw new FormatException($"unknown binary reply type {kind}");
        int index = data[5], total = data[6], count = data[7];
        var offset = 8;
        var items = new List<TrafficItem>(count);
        for (var i = 0; i < count; i++)
        {
            var id = ReadString(data, ref offset);
            var s = data.AsSpan(offset);
            var lat = BinaryPrimitives.ReadInt32BigEndian(s);
            var lng = BinaryPrimitives.ReadInt32BigEndian(s[4..]);
            var alt = BinaryPrimitives.ReadInt16BigEndian(s[8..]);
            var ts = BinaryPrimitives.ReadUInt32BigEndian(s[10..]);
            var gs = BinaryPrimitives.ReadUInt16BigEndian(s[14..]);
            var course = BinaryPrimitives.ReadUInt16BigEndian(s[16..]);
            var code = s[18];
            var status = s[19];
            var flags = s[20];
            offset += 21;
            double? verticalRate = null;
            int? distance = null;
            string? callSign = null, transponder = null;
            Advisory? advisory = null;
            if ((flags & FlagVerticalRate) != 0)
            {
                verticalRate = BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(offset)) / 10.0;
                offset += 2;
            }
            if ((flags & ReplyFlagDistance) != 0)
            {
                distance = (int)Math.Min(BinaryPrimitives.ReadUInt32BigEndian(data.AsSpan(offset)), int.MaxValue);
                offset += 4;
            }
            if ((flags & FlagCallSign) != 0) callSign = ReadString(data, ref offset);
            if ((flags & ReplyFlagTransponder) != 0) transponder = ReadString(data, ref offset);
            if ((flags & ReplyFlagAdvisoryRadius) != 0)
            {
                // An advisory's radius in metres (specification 4.9, 5.2), the last field of the item: a reader that
                // skipped it would misread every item after the advisory.
                if (offset + 2 > data.Length) throw new FormatException("truncated reply");
                advisory = new Advisory(BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(offset)), null, null);
                offset += 2;
            }
            items.Add(new TrafficItem
            {
                Id = id,
                Latitude = lat / 1e7,
                Longitude = lng / 1e7,
                Altitude = alt,
                LastUpdate = ts,
                GroundSpeed = gs / 10.0,
                Course = course / 10.0,
                AircraftType = AircraftTypes.NameOf(code),
                Status = status == 0 ? AircraftStatus.Grounded : AircraftStatus.Airborne,
                VerticalRate = verticalRate,
                CallSign = callSign,
                TransponderType = transponder,
                Distance = distance,
                Advisory = advisory,
            });
        }
        return new Reply { Index = index, Total = total, Items = items };
    }

    internal static Reply DecodeReply(byte[] data)
    {
        if (data.Length >= 4 && data.AsSpan(0, 4).SequenceEqual(BinaryPrefix)) return DecodeBinaryReply(data);
        if (data.Length >= 4 && data.AsSpan(0, 4).SequenceEqual(TextPrefix)) return DecodeTextReply(data);
        throw new FormatException("not a SafeSky Network API reply");
    }
}
