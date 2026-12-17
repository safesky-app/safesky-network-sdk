package safeskynetwork

// Reply encoding, for the tests: mirrors BinaryUdpCodec.encodeReply (the server) as the Python library's
// _codec.encode_binary_reply does, with integer speeds, course and vertical rate.

import "encoding/binary"

func truncate(s string, n int) string {
	if len(s) > n {
		return s[:n]
	}
	return s
}

func encodeBinaryReply(index, total int, items []TrafficItem) []byte {
	out := append([]byte{}, binaryPrefix...)
	out = append(out, replyTraffic, byte(index), byte(total), byte(len(items)))
	for _, t := range items {
		id := truncate(t.ID, 20)
		callSign := truncate(t.CallSign, 16)
		transponder := truncate(t.TransponderType, 12)
		var flags byte
		if callSign != "" {
			flags |= flagCallSign
		}
		if t.VerticalRate != nil {
			flags |= flagVerticalRate
		}
		if t.Distance != nil {
			flags |= replyFlagDistance
		}
		if transponder != "" {
			flags |= replyFlagTransponder
		}
		// Only an advisory carries its radius, capped at 65535 metres.
		radius, hasRadius := advisoryRadius(t)
		if hasRadius {
			flags |= replyFlagAdvisoryRadius
		}
		altitude := 0.0
		if t.Altitude != nil {
			altitude = *t.Altitude
		}
		code, _ := TypeCode(t.AircraftType)
		status := byte(1)
		if t.Status == Grounded {
			status = 0
		}
		out = append(append(out, byte(len(id))), id...)
		out = binary.BigEndian.AppendUint32(out, uint32(int32(scaled(t.Latitude, 1e7))))
		out = binary.BigEndian.AppendUint32(out, uint32(int32(scaled(t.Longitude, 1e7))))
		out = binary.BigEndian.AppendUint16(out, uint16(int16(altitude)))
		out = binary.BigEndian.AppendUint32(out, uint32(t.LastUpdate))
		out = binary.BigEndian.AppendUint16(out, uint16(int(t.GroundSpeed)*10))
		out = binary.BigEndian.AppendUint16(out, uint16(int(t.Course)*10))
		out = append(out, byte(code), status, flags)
		if t.VerticalRate != nil {
			out = binary.BigEndian.AppendUint16(out, uint16(int16(int(*t.VerticalRate)*10)))
		}
		if t.Distance != nil {
			out = binary.BigEndian.AppendUint32(out, uint32(*t.Distance))
		}
		if callSign != "" {
			out = append(append(out, byte(len(callSign))), callSign...)
		}
		if transponder != "" {
			out = append(append(out, byte(len(transponder))), transponder...)
		}
		if hasRadius {
			out = binary.BigEndian.AppendUint16(out, radius)
		}
	}
	return out
}

// advisoryRadius is the radius a reply item carries: an advisory's, capped to the u16 of the binary layout.
func advisoryRadius(t TrafficItem) (uint16, bool) {
	if !t.IsAdvisory() || t.Advisory == nil {
		return 0, false
	}
	return uint16(min(max(t.Advisory.Radius, 0), 0xFFFF)), true
}

// encodeTextReplyRows mirrors TextUdpCodec.encodeReply (the server): thirteen elements per item, fourteen for an
// advisory's radius.
func encodeTextReplyRows(items []TrafficItem) []byte {
	optionalNumber := func(b []byte, x *float64) []byte {
		if x == nil {
			return append(b, "null"...)
		}
		return appendJSONNumber(b, *x)
	}
	optionalString := func(b []byte, s string) []byte {
		if s == "" {
			return append(b, "null"...)
		}
		return appendJSONString(b, s)
	}
	out := []byte{'['}
	for i, t := range items {
		if i > 0 {
			out = append(out, ',')
		}
		code, _ := TypeCode(t.AircraftType)
		status := "A"
		if t.Status == Grounded {
			status = "G"
		}
		out = append(out, '[')
		out = appendJSONString(out, t.ID)
		for _, x := range []float64{t.Latitude, t.Longitude} {
			out = appendJSONNumber(append(out, ','), x)
		}
		out = optionalNumber(append(out, ','), t.Altitude)
		for _, x := range []float64{float64(t.LastUpdate), t.GroundSpeed, t.Course, float64(code)} {
			out = appendJSONNumber(append(out, ','), x)
		}
		out = appendJSONString(append(out, ','), status)
		out = optionalNumber(append(out, ','), t.VerticalRate)
		out = optionalString(append(out, ','), t.CallSign)
		out = optionalString(append(out, ','), t.TransponderType)
		out = optionalNumber(append(out, ','), t.Distance)
		if t.IsAdvisory() && t.Advisory != nil {
			out = appendJSONNumber(append(out, ','), float64(t.Advisory.Radius))
		}
		out = append(out, ']')
	}
	return append(out, ']')
}

func encodeBinaryRefusal(r Refusal) []byte {
	message := truncate(r.Message, 300)
	out := append([]byte{}, binaryPrefix...)
	out = append(out, replyRefusal)
	out = binary.BigEndian.AppendUint16(out, uint16(r.Status))
	out = append(append(out, byte(len(r.Reason))), r.Reason...)
	out = append(append(out, byte(len(r.Field))), r.Field...)
	out = binary.BigEndian.AppendUint16(out, uint16(len(message)))
	return append(out, message...)
}
