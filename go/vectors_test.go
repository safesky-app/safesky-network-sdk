package safeskynetwork

// The shared test vectors (API specification 4.7): every library and the server pass the same file.

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

type vectors struct {
	Key              string `json:"key"`
	Kid              string `json:"kid"`
	HTTPKeyHex       string `json:"http_key_hex"`
	UDPKeyHex        string `json:"udp_key_hex"`
	Body             string `json:"body"`
	Host             string `json:"host"`
	Date             string `json:"date"`
	Nonce            string `json:"nonce"`
	Method           string `json:"method"`
	Path             string `json:"path"`
	Query            string `json:"query"`
	CanonicalRequest string `json:"canonical_request"`
	HTTPSignature    string `json:"http_signature"`
	UDPSignature     string `json:"udp_signature"`
	UDPDatagrams     []struct {
		Name               string   `json:"name"`
		Position           Position `json:"position"`
		TextPayload        string   `json:"text_payload"`
		TextSignature      string   `json:"text_signature"`
		TextDatagram       string   `json:"text_datagram"`
		BinaryPayloadHex   string   `json:"binary_payload_hex"`
		BinarySignatureHex string   `json:"binary_signature_hex"`
		BinaryDatagramHex  string   `json:"binary_datagram_hex"`
	} `json:"udp_datagrams"`
	BinaryReply struct {
		Index int           `json:"index"`
		Total int           `json:"total"`
		Items []TrafficItem `json:"items"`
		Hex   string        `json:"hex"`
	} `json:"binary_reply"`
	BinaryRefusal struct {
		Refusal
		Hex string `json:"hex"`
	} `json:"binary_refusal"`
	TextReply struct {
		Datagram string        `json:"datagram"`
		Items    []TrafficItem `json:"items"`
	} `json:"text_reply"`
	TextRefusal struct {
		Datagram string `json:"datagram"`
	} `json:"text_refusal"`
	BinaryAdvisoryReply struct {
		Index int           `json:"index"`
		Total int           `json:"total"`
		Items []TrafficItem `json:"items"`
		Hex   string        `json:"hex"`
	} `json:"binary_advisory_reply"`
	TextAdvisoryReply struct {
		Datagram string        `json:"datagram"`
		Items    []TrafficItem `json:"items"`
	} `json:"text_advisory_reply"`
}

func loadVectors(t *testing.T) vectors {
	t.Helper()
	data, err := os.ReadFile(filepath.Join("..", "test-vectors", "network-api-vectors.json"))
	if err != nil {
		t.Fatalf("read the shared vectors: %v", err)
	}
	var v vectors
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatalf("parse the shared vectors: %v", err)
	}
	if len(v.UDPDatagrams) == 0 || len(v.BinaryReply.Items) == 0 || len(v.TextReply.Items) == 0 ||
		len(v.BinaryAdvisoryReply.Items) == 0 || len(v.TextAdvisoryReply.Items) == 0 {
		t.Fatal("the shared vectors are incomplete")
	}
	return v
}

func mustHex(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(s)
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestVectorKidAndKeys(t *testing.T) {
	v := loadVectors(t)
	if got := deriveKid(v.Key); got != v.Kid {
		t.Errorf("kid: got %s, want %s", got, v.Kid)
	}
	if got := hex.EncodeToString(deriveKey(v.Key, infoHTTP)); got != v.HTTPKeyHex {
		t.Errorf("http key: got %s, want %s", got, v.HTTPKeyHex)
	}
	if got := hex.EncodeToString(deriveKey(v.Key, infoUDP)); got != v.UDPKeyHex {
		t.Errorf("udp key: got %s, want %s", got, v.UDPKeyHex)
	}
}

func TestVectorCanonicalRequestAndHTTPSignature(t *testing.T) {
	v := loadVectors(t)
	canonical := canonicalRequest(v.Method, v.Path, v.Query, v.Host, v.Date, v.Nonce, []byte(v.Body))
	if canonical != v.CanonicalRequest {
		t.Errorf("canonical request:\n%s\nwant:\n%s", canonical, v.CanonicalRequest)
	}
	if got := signHTTP(deriveKey(v.Key, infoHTTP), canonical); got != v.HTTPSignature {
		t.Errorf("http signature: got %s, want %s", got, v.HTTPSignature)
	}
}

func TestVectorUDPSignature(t *testing.T) {
	v := loadVectors(t)
	if got := b64url(signUDP(deriveKey(v.Key, infoUDP), []byte(v.Body))); got != v.UDPSignature {
		t.Errorf("udp signature: got %s, want %s", got, v.UDPSignature)
	}
}

func TestQueryIsSortedAsRawStrings(t *testing.T) {
	if got := canonicalQuery("lat=50&b=1&a=2"); got != "a=2&b=1&lat=50" {
		t.Errorf("got %s", got)
	}
	if got := canonicalQuery(""); got != "" {
		t.Errorf("got %q", got)
	}
}

func TestVectorTextAndBinaryDatagrams(t *testing.T) {
	v := loadVectors(t)
	udpKey := deriveKey(v.Key, infoUDP)
	for _, d := range v.UDPDatagrams {
		t.Run(d.Name, func(t *testing.T) {
			p := d.Position
			text := textPayload(p)
			if string(text) != d.TextPayload {
				t.Errorf("text payload:\n%s\nwant:\n%s", text, d.TextPayload)
			}
			if got := b64url(signUDP(udpKey, text)); got != d.TextSignature {
				t.Errorf("text signature: got %s, want %s", got, d.TextSignature)
			}
			if got := string(textDatagram(v.Key, p)); got != d.TextDatagram {
				t.Errorf("text datagram:\n%s\nwant:\n%s", got, d.TextDatagram)
			}
			payload, err := binaryPayload(p)
			if err != nil {
				t.Fatal(err)
			}
			if got := hex.EncodeToString(payload); got != d.BinaryPayloadHex {
				t.Errorf("binary payload: got %s, want %s", got, d.BinaryPayloadHex)
			}
			if got := hex.EncodeToString(signUDP(udpKey, payload)); got != d.BinarySignatureHex {
				t.Errorf("binary signature: got %s, want %s", got, d.BinarySignatureHex)
			}
			datagram, err := binaryDatagram(v.Key, p)
			if err != nil {
				t.Fatal(err)
			}
			if got := hex.EncodeToString(datagram); got != d.BinaryDatagramHex {
				t.Errorf("binary datagram: got %s, want %s", got, d.BinaryDatagramHex)
			}
		})
	}
}

func compareItems(t *testing.T, want, got []TrafficItem) {
	t.Helper()
	if len(want) != len(got) {
		t.Fatalf("got %d items, want %d", len(got), len(want))
	}
	for i := range want {
		if !reflect.DeepEqual(want[i], got[i]) {
			t.Errorf("item %d:\n got %s\nwant %s", i, describe(got[i]), describe(want[i]))
		}
	}
}

func describe(item TrafficItem) string {
	b, _ := json.Marshal(item)
	return string(b)
}

func TestVectorBinaryReplyDecodes(t *testing.T) {
	v := loadVectors(t)
	r, err := decodeReply(mustHex(t, v.BinaryReply.Hex))
	if err != nil {
		t.Fatal(err)
	}
	if r.index != v.BinaryReply.Index || r.total != v.BinaryReply.Total {
		t.Errorf("parts: got %d/%d, want %d/%d", r.index, r.total, v.BinaryReply.Index, v.BinaryReply.Total)
	}
	compareItems(t, v.BinaryReply.Items, r.items)
	// The test encoder mirrors the server's and gives back the same bytes.
	if got := hex.EncodeToString(encodeBinaryReply(v.BinaryReply.Index, v.BinaryReply.Total, v.BinaryReply.Items)); got != v.BinaryReply.Hex {
		t.Errorf("binary reply encoding: got %s, want %s", got, v.BinaryReply.Hex)
	}
}

func TestVectorBinaryRefusalDecodes(t *testing.T) {
	v := loadVectors(t)
	r, err := decodeReply(mustHex(t, v.BinaryRefusal.Hex))
	if err != nil {
		t.Fatal(err)
	}
	if r.refusal == nil || *r.refusal != v.BinaryRefusal.Refusal {
		t.Errorf("got %+v, want %+v", r.refusal, v.BinaryRefusal.Refusal)
	}
	if got := hex.EncodeToString(encodeBinaryRefusal(v.BinaryRefusal.Refusal)); got != v.BinaryRefusal.Hex {
		t.Errorf("binary refusal encoding: got %s, want %s", got, v.BinaryRefusal.Hex)
	}
}

func TestVectorTextReplyAndRefusalDecode(t *testing.T) {
	v := loadVectors(t)
	r, err := decodeReply([]byte(v.TextReply.Datagram))
	if err != nil {
		t.Fatal(err)
	}
	if r.index != 1 || r.total != 2 {
		t.Errorf("parts: got %d/%d, want 1/2", r.index, r.total)
	}
	compareItems(t, v.TextReply.Items, r.items)
	r, err = decodeReply([]byte(v.TextRefusal.Datagram))
	if err != nil {
		t.Fatal(err)
	}
	want := Refusal{Status: 400, Reason: "units", Field: "altitude",
		Message: "Altitude is in metres above mean sea level, between -500 and 15000."}
	if r.refusal == nil || *r.refusal != want {
		t.Errorf("got %+v, want %+v", r.refusal, want)
	}
}

func TestVectorAdvisoryRadiusDecodesInBothLayouts(t *testing.T) {
	// An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1): the
	// advisory gets it, and the aircraft after it is read whole.
	v := loadVectors(t)
	for _, c := range []struct {
		name  string
		raw   []byte
		items []TrafficItem
	}{
		{"binary_advisory_reply", mustHex(t, v.BinaryAdvisoryReply.Hex), v.BinaryAdvisoryReply.Items},
		{"text_advisory_reply", []byte(v.TextAdvisoryReply.Datagram), v.TextAdvisoryReply.Items},
	} {
		t.Run(c.name, func(t *testing.T) {
			r, err := decodeReply(c.raw)
			if err != nil {
				t.Fatal(err)
			}
			if r.refusal != nil || r.index != 1 || r.total != 1 {
				t.Errorf("reply: %d/%d, refusal %+v", r.index, r.total, r.refusal)
			}
			compareItems(t, c.items, r.items)
			if len(r.items) != 3 {
				t.Fatalf("got %d items", len(r.items))
			}
			if a := r.items[1].Advisory; a == nil || !reflect.DeepEqual(*a, Advisory{Radius: 450}) || !r.items[1].IsAdvisory() {
				t.Errorf("the advisory carries its radius only: %s", describe(r.items[1]))
			}
			if r.items[0].Advisory != nil || r.items[2].Advisory != nil {
				t.Errorf("an aircraft has no advisory: %s, %s", describe(r.items[0]), describe(r.items[2]))
			}
			if r.items[2].CallSign != "OO-XYZ" || r.items[2].TransponderType != "ADSB" || *r.items[2].Distance != 700 {
				t.Errorf("the aircraft after the advisory: %s", describe(r.items[2]))
			}
		})
	}
}

func TestVectorAdvisoryRadiusEncodesAsTheServer(t *testing.T) {
	v := loadVectors(t)
	b := v.BinaryAdvisoryReply
	if got := hex.EncodeToString(encodeBinaryReply(b.Index, b.Total, b.Items)); got != b.Hex {
		t.Errorf("binary advisory reply encoding:\n got %s\nwant %s", got, b.Hex)
	}
	_, body, _ := strings.Cut(v.TextAdvisoryReply.Datagram, "\n")
	if got := string(encodeTextReplyRows(v.TextAdvisoryReply.Items)); got != body {
		t.Errorf("text advisory reply rows:\n got %s\nwant %s", got, body)
	}
	// Only an advisory carries the radius: an aircraft with an Advisory keeps thirteen elements and no flag.
	aircraft := b.Items[0]
	aircraft.Advisory = &Advisory{Radius: 10}
	if !bytes.Equal(encodeBinaryReply(1, 1, []TrafficItem{aircraft}), encodeBinaryReply(1, 1, b.Items[:1])) ||
		!bytes.Equal(encodeTextReplyRows([]TrafficItem{aircraft}), encodeTextReplyRows(b.Items[:1])) {
		t.Error("an aircraft never carries a radius")
	}
	// The radius is capped at 65535 metres.
	wide := b.Items[1]
	wide.Advisory = &Advisory{Radius: 70000}
	r, err := decodeReply(encodeBinaryReply(1, 1, []TrafficItem{wide}))
	if err != nil || r.items[0].Advisory == nil || r.items[0].Advisory.Radius != 65535 {
		t.Errorf("capped radius: %+v, %v", r, err)
	}
}

func TestTypeCodesAreFrozen(t *testing.T) {
	for name, code := range map[string]int{"MOTORPLANE": 7, "THREE_AXES_LIGHT_PLANE": 14, "SLACKLINE": 18, "UNKNOWN": 0} {
		if got, ok := TypeCode(name); !ok || got != code {
			t.Errorf("%s: got %d, want %d", name, got, code)
		}
	}
	if len(TypeCodes) != 19 || len(SendableTypes) != 16 {
		t.Errorf("got %d codes and %d sendable types", len(TypeCodes), len(SendableTypes))
	}
	if TypeName(200) != "UNKNOWN" || TypeName(-1) != "UNKNOWN" {
		t.Error("a code not known is UNKNOWN")
	}
}

func TestTextNumbersAreWrittenAsTheReference(t *testing.T) {
	for x, want := range map[float64]string{
		450: "450", -12.4: "-12.4", 0.0001: "0.0001", 0.00005: "5e-05", 1.5e-5: "1.5e-05", 50.6812345: "50.6812345",
		-1.5: "-1.5", 270: "270", 1e16: "10000000000000000",
	} {
		if got := string(appendJSONNumber(nil, x)); got != want {
			t.Errorf("%v: got %s, want %s", x, got, want)
		}
	}
	if got := string(appendJSONNumber(nil, negativeZero())); got != "0" {
		t.Errorf("-0: got %s", got)
	}
	if got := string(appendJSONString(nil, "a\"b\\c\n<é>\U0001F600")); got != `"a\"b\\c\n<\u00e9>\ud83d\ude00"` {
		t.Errorf("string: got %s", got)
	}
}

func negativeZero() float64 {
	z := 0.0
	return -z
}

func TestRoundingIsHalfUp(t *testing.T) {
	// floor(x + 0.5), as Java's Math.round: half values go up, negative ones too.
	for _, c := range []struct{ x, factor, want float64 }{
		{2.5, 1, 3}, {-2.5, 1, -2}, {-1.55, 10, -15}, {0.05, 10, 1}, {50.6943, 1e7, 506943000},
	} {
		if got := scaled(c.x, c.factor); got != c.want {
			t.Errorf("%v x %v: got %v, want %v", c.x, c.factor, got, c.want)
		}
	}
}
