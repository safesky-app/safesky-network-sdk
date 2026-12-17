package safeskynetwork

// The two UDP layouts (API specification 5.2).
//
// Text, SSN1: one ASCII header line "SSN1 <kid> <signature>", then the position as a positional JSON array.
// Binary, SSN2: "SSN2" | kid (16 bytes) | signature (16 bytes) | payload, big endian, one byte lengths.
// The reference implementation is BinaryUdpCodec and TextUdpCodec in the safesky-network-api module; the shared
// test vectors (sdk/test-vectors) keep the two in agreement.

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"strconv"
	"strings"
)

var (
	textPrefix   = []byte("SSN1")
	binaryPrefix = []byte("SSN2")
)

const (
	replyTraffic = 0x01
	replyRefusal = 0x02

	flagCallSign         = 0x01
	flagVerticalRate     = 0x02
	flagAccuracy         = 0x04
	flagAltitudeAccuracy = 0x08
	replyFlagDistance    = 0x04
	replyFlagTransponder = 0x08
	// replyFlagAdvisoryRadius marks an advisory's radius in metres, a u16 after the transponder type
	// (specification 4.9, 5.2).
	replyFlagAdvisoryRadius = 0x10
	rfIDsShift              = 4
)

// scaled rounds x * factor half up, as Java's Math.round does: floor(x * factor + 0.5). The conversion to
// float64 stops the compiler from fusing the multiplication and the addition, which would round differently.
func scaled(x, factor float64) float64 {
	return math.Floor(float64(x*factor) + 0.5)
}

// ---------------------------------------------------------------- JSON as the reference writes it

// appendJSONNumber writes a number for the text layout: integral values without a decimal part, others in the
// shortest form that reads back as the same number.
func appendJSONNumber(b []byte, x float64) []byte {
	if x == math.Trunc(x) {
		if x == 0 {
			return append(b, '0') // also for -0
		}
		return strconv.AppendFloat(b, x, 'f', 0, 64)
	}
	// As Python's repr: the exponent form below 1e-4 only (a value of 1e16 or more is always integral).
	if math.Abs(x) < 1e-4 {
		return strconv.AppendFloat(b, x, 'e', -1, 64)
	}
	return strconv.AppendFloat(b, x, 'f', -1, 64)
}

// appendJSONString writes a JSON string in ASCII: every character outside space to tilde is escaped.
func appendJSONString(b []byte, s string) []byte {
	const hexDigits = "0123456789abcdef"
	b = append(b, '"')
	for _, r := range s {
		switch {
		case r == '"':
			b = append(b, '\\', '"')
		case r == '\\':
			b = append(b, '\\', '\\')
		case r == '\n':
			b = append(b, '\\', 'n')
		case r == '\r':
			b = append(b, '\\', 'r')
		case r == '\t':
			b = append(b, '\\', 't')
		case r == '\b':
			b = append(b, '\\', 'b')
		case r == '\f':
			b = append(b, '\\', 'f')
		case r >= 0x20 && r <= 0x7e:
			b = append(b, byte(r))
		default:
			units := []rune{r}
			if r > 0xffff {
				r -= 0x10000
				units = []rune{0xd800 + (r >> 10), 0xdc00 + (r & 0x3ff)}
			}
			for _, u := range units {
				b = append(b, '\\', 'u', hexDigits[u>>12&0xf], hexDigits[u>>8&0xf], hexDigits[u>>4&0xf], hexDigits[u&0xf])
			}
		}
	}
	return append(b, '"')
}

// ---------------------------------------------------------------- positions

func textPayload(p Position) []byte {
	code, _ := TypeCode(p.AircraftType)
	b := []byte{'['}
	b = appendJSONString(b, p.ID)
	for _, x := range []float64{p.Latitude, p.Longitude, p.Altitude} {
		b = appendJSONNumber(append(b, ','), x)
	}
	b = strconv.AppendInt(append(b, ','), p.LastUpdate, 10)
	b = appendJSONNumber(append(b, ','), p.GroundSpeed)
	b = appendJSONNumber(append(b, ','), p.Course)
	b = strconv.AppendInt(append(b, ','), int64(code), 10)
	if p.Status == Grounded {
		b = append(b, `,"G"`...)
	} else {
		b = append(b, `,"A"`...)
	}
	// Trailing optional elements may be left out (elements 9 to 11).
	hasRf, hasCall, hasVr := len(p.RfIDs) > 0, p.CallSign != "", p.VerticalRate != nil
	if hasVr || hasCall || hasRf {
		b = append(b, ',')
		if hasVr {
			b = appendJSONNumber(b, *p.VerticalRate)
		} else {
			b = append(b, "null"...)
		}
	}
	if hasCall || hasRf {
		b = append(b, ',')
		if hasCall {
			b = appendJSONString(b, p.CallSign)
		} else {
			b = append(b, "null"...)
		}
	}
	if hasRf {
		b = append(b, ",["...)
		for i, rf := range p.RfIDs {
			if i > 0 {
				b = append(b, ',')
			}
			b = appendJSONString(b, rf)
		}
		b = append(b, ']')
	}
	return append(b, ']')
}

func fits(field string, v, lo, hi float64) error {
	if v < lo || v > hi {
		return &ValidationError{Field: field, Message: fmt.Sprintf("%g does not fit the binary layout", v)}
	}
	return nil
}

func appendShortString(b []byte, field, s string) ([]byte, error) {
	if len(s) > 255 {
		return nil, &ValidationError{Field: field, Message: "at most 255 characters in the binary layout"}
	}
	return append(append(b, byte(len(s))), s...), nil
}

func binaryPayload(p Position) ([]byte, error) {
	rfIDs := p.RfIDs
	if len(rfIDs) > 3 {
		rfIDs = rfIDs[:3]
	}
	flags := byte(len(rfIDs) << rfIDsShift)
	if p.CallSign != "" {
		flags |= flagCallSign
	}
	if p.VerticalRate != nil {
		flags |= flagVerticalRate
	}
	if p.Accuracy != nil {
		flags |= flagAccuracy
	}
	if p.AltitudeAccuracy != nil {
		flags |= flagAltitudeAccuracy
	}
	lat, lng := scaled(p.Latitude, 1e7), scaled(p.Longitude, 1e7)
	alt, gs, course := scaled(p.Altitude, 1), scaled(p.GroundSpeed, 10), scaled(p.Course, 10)
	for _, check := range []error{
		fits("latitude", lat, math.MinInt32, math.MaxInt32), fits("longitude", lng, math.MinInt32, math.MaxInt32),
		fits("altitude", alt, math.MinInt16, math.MaxInt16), fits("ground_speed", gs, 0, math.MaxUint16),
		fits("course", course, 0, math.MaxUint16),
	} {
		if check != nil {
			return nil, check
		}
	}
	code, _ := TypeCode(p.AircraftType)
	status := byte(1)
	if p.Status == Grounded {
		status = 0
	}
	b, err := appendShortString([]byte{flags}, "id", p.ID)
	if err != nil {
		return nil, err
	}
	b = binary.BigEndian.AppendUint32(b, uint32(int32(lat)))
	b = binary.BigEndian.AppendUint32(b, uint32(int32(lng)))
	b = binary.BigEndian.AppendUint16(b, uint16(int16(alt)))
	b = binary.BigEndian.AppendUint32(b, uint32(p.LastUpdate))
	b = binary.BigEndian.AppendUint16(b, uint16(gs))
	b = binary.BigEndian.AppendUint16(b, uint16(course))
	b = append(b, byte(code), status)
	if p.VerticalRate != nil {
		vr := scaled(*p.VerticalRate, 10)
		if err := fits("vertical_rate", vr, math.MinInt16, math.MaxInt16); err != nil {
			return nil, err
		}
		b = binary.BigEndian.AppendUint16(b, uint16(int16(vr)))
	}
	if p.Accuracy != nil {
		a := scaled(*p.Accuracy, 1)
		if err := fits("accuracy", a, 0, math.MaxUint16); err != nil {
			return nil, err
		}
		b = binary.BigEndian.AppendUint16(b, uint16(a))
	}
	if p.AltitudeAccuracy != nil {
		a := scaled(*p.AltitudeAccuracy, 1)
		if err := fits("altitude_accuracy", a, 0, math.MaxUint16); err != nil {
			return nil, err
		}
		b = binary.BigEndian.AppendUint16(b, uint16(a))
	}
	if p.CallSign != "" {
		if b, err = appendShortString(b, "call_sign", p.CallSign); err != nil {
			return nil, err
		}
	}
	for _, rf := range rfIDs {
		if b, err = appendShortString(b, "rf_ids", rf); err != nil {
			return nil, err
		}
	}
	return b, nil
}

func textDatagram(apiKey string, p Position) []byte {
	payload := textPayload(p)
	signature := signUDP(deriveKey(apiKey, infoUDP), payload)
	header := "SSN1 " + deriveKid(apiKey) + " " + b64url(signature) + "\n"
	return append([]byte(header), payload...)
}

func binaryDatagram(apiKey string, p Position) ([]byte, error) {
	payload, err := binaryPayload(p)
	if err != nil {
		return nil, err
	}
	signature := signUDP(deriveKey(apiKey, infoUDP), payload)
	out := make([]byte, 0, 36+len(payload))
	out = append(out, binaryPrefix...)
	out = append(out, kidBytes(apiKey)...)
	out = append(out, signature...)
	return append(out, payload...), nil
}

// ---------------------------------------------------------------- replies

// reply is one reply datagram: part index of total with its aircraft, or a refusal.
type reply struct {
	index, total int
	items        []TrafficItem
	refusal      *Refusal
}

var errNotAReply = errors.New("not a SafeSky Network API reply")

func jsonFloat(v any) (float64, bool) {
	if n, ok := v.(json.Number); ok {
		f, err := n.Float64()
		return f, err == nil
	}
	return 0, false
}

func jsonString(v any) string {
	s, _ := v.(string)
	return s
}

func itemFromRow(row []any) (TrafficItem, error) {
	for len(row) < 14 {
		row = append(row, nil)
	}
	id, ok := row[0].(string)
	lat, okLat := jsonFloat(row[1])
	lng, okLng := jsonFloat(row[2])
	if !ok || !okLat || !okLng {
		return TrafficItem{}, errNotAReply
	}
	item := TrafficItem{ID: id, Latitude: lat, Longitude: lng, Status: Airborne}
	if v, ok := jsonFloat(row[3]); ok {
		item.Altitude = Float(v)
	}
	if v, ok := jsonFloat(row[4]); ok {
		item.LastUpdate = int64(v)
	}
	item.GroundSpeed, _ = jsonFloat(row[5])
	item.Course, _ = jsonFloat(row[6])
	code, _ := jsonFloat(row[7])
	item.AircraftType = TypeName(int(code))
	if row[8] == "G" {
		item.Status = Grounded
	}
	if v, ok := jsonFloat(row[9]); ok {
		item.VerticalRate = Float(v)
	}
	item.CallSign = jsonString(row[10])
	item.TransponderType = jsonString(row[11])
	if v, ok := jsonFloat(row[12]); ok {
		item.Distance = Float(v)
	}
	// A fourteenth element is an advisory's radius in metres (specification 4.9, 5.2): over UDP the advisory
	// carries the radius only.
	if v, ok := jsonFloat(row[13]); ok {
		item.Advisory = &Advisory{Radius: int(v)}
	}
	return item, nil
}

func decodeJSON(data []byte, v any) error {
	d := json.NewDecoder(bytes.NewReader(data))
	d.UseNumber()
	return d.Decode(v)
}

func decodeTextReply(data []byte) (*reply, error) {
	head, body, _ := bytes.Cut(data, []byte("\n"))
	parts := strings.Fields(string(head))
	if len(parts) >= 2 && parts[1] == "ERR" {
		var d struct {
			Status  *int    `json:"status"`
			Reason  string  `json:"reason"`
			Field   *string `json:"field"`
			Message string  `json:"message"`
		}
		if err := json.Unmarshal(body, &d); err != nil {
			return nil, err
		}
		r := &Refusal{Status: 400, Reason: d.Reason, Message: d.Message}
		if d.Status != nil {
			r.Status = *d.Status
		}
		if d.Field != nil {
			r.Field = *d.Field
		}
		return &reply{index: 1, total: 1, refusal: r}, nil
	}
	if len(parts) < 3 || parts[1] != "OK" {
		return nil, errNotAReply
	}
	a, b, ok := strings.Cut(parts[2], "/")
	index, err1 := strconv.Atoi(a)
	total, err2 := strconv.Atoi(b)
	if !ok || err1 != nil || err2 != nil {
		return nil, errNotAReply
	}
	out := &reply{index: index, total: total}
	if len(bytes.TrimSpace(body)) == 0 {
		return out, nil
	}
	var rows [][]any
	if err := decodeJSON(body, &rows); err != nil {
		return nil, err
	}
	for _, row := range rows {
		item, err := itemFromRow(row)
		if err != nil {
			return nil, err
		}
		out.items = append(out.items, item)
	}
	return out, nil
}

// reader reads a binary reply and remembers the first read past the end.
type reader struct {
	b   []byte
	o   int
	bad bool
}

func (r *reader) take(n int) []byte {
	if r.bad || r.o+n > len(r.b) {
		r.bad = true
		return make([]byte, n)
	}
	out := r.b[r.o : r.o+n]
	r.o += n
	return out
}

func (r *reader) u8() byte        { return r.take(1)[0] }
func (r *reader) u16() uint16     { return binary.BigEndian.Uint16(r.take(2)) }
func (r *reader) u32() uint32     { return binary.BigEndian.Uint32(r.take(4)) }
func (r *reader) str() string     { return string(r.take(int(r.u8()))) }
func (r *reader) longStr() []byte { return r.take(int(r.u16())) }

func decodeBinaryReply(data []byte) (*reply, error) {
	if !bytes.HasPrefix(data, binaryPrefix) {
		return nil, errNotAReply
	}
	r := &reader{b: data, o: 4}
	kind := r.u8()
	switch kind {
	case replyRefusal:
		status := int(r.u16())
		reason := r.str()
		field := r.str()
		message := strings.ToValidUTF8(string(r.longStr()), "�")
		if r.bad {
			return nil, errNotAReply
		}
		return &reply{index: 1, total: 1, refusal: &Refusal{Status: status, Reason: reason, Field: field, Message: message}}, nil
	case replyTraffic:
	default:
		return nil, fmt.Errorf("unknown binary reply type %d", kind)
	}
	out := &reply{index: int(r.u8()), total: int(r.u8())}
	count := int(r.u8())
	for range count {
		item := TrafficItem{ID: r.str()}
		item.Latitude = float64(int32(r.u32())) / 1e7
		item.Longitude = float64(int32(r.u32())) / 1e7
		item.Altitude = Float(float64(int16(r.u16())))
		item.LastUpdate = int64(r.u32())
		item.GroundSpeed = float64(r.u16()) / 10
		item.Course = float64(r.u16()) / 10
		item.AircraftType = TypeName(int(r.u8()))
		item.Status = Airborne
		if r.u8() == 0 {
			item.Status = Grounded
		}
		flags := r.u8()
		if flags&flagVerticalRate != 0 {
			item.VerticalRate = Float(float64(int16(r.u16())) / 10)
		}
		if flags&replyFlagDistance != 0 {
			item.Distance = Float(float64(r.u32()))
		}
		if flags&flagCallSign != 0 {
			item.CallSign = r.str()
		}
		if flags&replyFlagTransponder != 0 {
			item.TransponderType = r.str()
		}
		if flags&replyFlagAdvisoryRadius != 0 {
			// An advisory's radius in metres; a reader that skipped it would misread every item after the advisory.
			item.Advisory = &Advisory{Radius: int(r.u16())}
		}
		if r.bad {
			return nil, errNotAReply
		}
		out.items = append(out.items, item)
	}
	return out, nil
}

func decodeReply(data []byte) (*reply, error) {
	switch {
	case bytes.HasPrefix(data, binaryPrefix):
		return decodeBinaryReply(data)
	case bytes.HasPrefix(data, textPrefix):
		return decodeTextReply(data)
	}
	return nil, errNotAReply
}
