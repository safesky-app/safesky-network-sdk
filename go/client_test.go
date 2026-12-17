package safeskynetwork

// The client against local stand ins that verify signatures as the API does.

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"
)

const testKey = "ssn_test_unittest0000000000000000000000000000000000"

var other = TrafficItem{ID: "SN0123456789", Latitude: 50.7, Longitude: 4.4, Altitude: Float(600), LastUpdate: 1763200000,
	GroundSpeed: 30, Course: 90, AircraftType: "GLIDER", Status: Airborne, Distance: Float(1500)}

// advisory is a drone operation announced in an area, as a UDP reply or an older server returns it: among the
// items, told apart by its transponder type, without the advisory object.
var advisory = TrafficItem{ID: "SA7C1E2B9D40", Latitude: 50.843, Longitude: 4.355, Altitude: Float(120),
	LastUpdate: 1763200000, AircraftType: "UAV", Status: Airborne, CallSign: "Bridge inspection",
	TransponderType: "ADVISORY", Distance: Float(3100)}

// advisoryJSON is the same advisory as the API returns it over HTTPS, with its advisory object (specification 4.9).
var advisoryJSON = map[string]any{
	"id": "SA7C1E2B9D40", "latitude": 50.843, "longitude": 4.355, "altitude": 120, "last_update": 1763200000,
	"aircraft_type": "UAV", "status": "AIRBORNE", "call_sign": "Bridge inspection", "transponder_type": "ADVISORY",
	"distance": 3100,
	"advisory": map[string]any{
		"radius":  450,
		"remarks": "Inspection of the bridge, 2 drones",
		"area": map[string]any{"type": "Polygon",
			"coordinates": [][][]float64{{{4.35, 50.84}, {4.36, 50.84}, {4.36, 50.85}, {4.35, 50.84}}}},
	},
}

func position(id string) Position {
	return Position{ID: id, Latitude: 50.6943, Longitude: 4.3907, Altitude: 450, GroundSpeed: 42, Course: 270,
		AircraftType: "MOTORPLANE"}
}

// ---------------------------------------------------------------- HTTPS stand in

type answer struct {
	status  int
	headers map[string]string
	body    any // a value to encode, or func(request any) any
}

type seenRequest struct {
	method, path, query string
	gzip                bool
	json                any
	signedOK            bool
}

// fakeAPI verifies SS-HMAC like the server, then answers from the scenario in turn, the last answer repeating.
type fakeAPI struct {
	mu       sync.Mutex
	scenario []answer
	seen     []seenRequest
	nonces   map[string]bool
	server   *httptest.Server
}

var isoDate = regexp.MustCompile(`^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z$`)
var uuid4 = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

func newFakeAPI(t *testing.T, scenario ...answer) *fakeAPI {
	f := &fakeAPI{scenario: scenario, nonces: map[string]bool{}}
	f.server = httptest.NewServer(http.HandlerFunc(f.handle))
	t.Cleanup(f.server.Close)
	return f
}

func (f *fakeAPI) handle(w http.ResponseWriter, r *http.Request) {
	body, _ := io.ReadAll(r.Body)
	date, nonce := r.Header.Get("X-SS-Date"), r.Header.Get("X-SS-Nonce")
	canonical := canonicalRequest(r.Method, r.URL.Path, r.URL.RawQuery, r.Host, date, nonce, body)
	expected := signHTTP(deriveKey(testKey, infoHTTP), canonical)
	auth := r.Header.Get("Authorization")

	f.mu.Lock()
	ok := auth == authorizationHeader(deriveKid(testKey), expected) && !f.nonces[nonce] &&
		isoDate.MatchString(date) && uuid4.MatchString(nonce) && r.Header.Get("X-SS-Alg") == "SS-HMAC-SHA256-V1" &&
		r.Header.Get("User-Agent") == "safesky-network-go/0.3.0"
	f.nonces[nonce] = true
	gzipped := r.Header.Get("Content-Encoding") == "gzip"
	decoded := body
	if gzipped {
		z, err := gzip.NewReader(bytes.NewReader(body))
		if err == nil {
			decoded, _ = io.ReadAll(z)
		}
	}
	var parsed any
	if len(decoded) > 0 {
		_ = json.Unmarshal(decoded, &parsed)
	}
	f.seen = append(f.seen, seenRequest{method: r.Method, path: r.URL.Path, query: r.URL.RawQuery, gzip: gzipped,
		json: parsed, signedOK: ok})
	a := answer{status: 401, body: map[string]any{"reason": "signature", "field": nil, "message": "bad signature"}}
	if ok {
		a = f.scenario[min(len(f.seen)-1, len(f.scenario)-1)]
	}
	f.mu.Unlock()

	out := a.body
	if fn, isFn := out.(func(any) any); isFn {
		out = fn(parsed)
	}
	data, _ := json.Marshal(out)
	for name, value := range a.headers {
		w.Header().Set(name, value)
	}
	w.Header().Set("Content-Type", "application/json")
	// Like the API: answers over 1 KB are gzipped when the client accepts it.
	if len(data) > 1024 && strings.Contains(r.Header.Get("Accept-Encoding"), "gzip") {
		var buf bytes.Buffer
		z := gzip.NewWriter(&buf)
		_, _ = z.Write(data)
		_ = z.Close()
		data = buf.Bytes()
		w.Header().Set("Content-Encoding", "gzip")
	}
	w.WriteHeader(a.status)
	_, _ = w.Write(data)
}

func (f *fakeAPI) requests() []seenRequest {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]seenRequest{}, f.seen...)
}

// ---------------------------------------------------------------- UDP stand in

// fakeUDP verifies the UDP signature and replies with two datagrams, as the API cuts long replies.
type fakeUDP struct {
	conn     *net.UDPConn
	mu       sync.Mutex
	mode     string // reply, silent, refuse or advisory (the second datagram carries an advisory)
	received [][]byte
}

func newFakeUDP(t *testing.T) *fakeUDP {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	f := &fakeUDP{conn: conn, mode: "reply"}
	t.Cleanup(func() { _ = conn.Close() })
	go f.run()
	return f
}

func (f *fakeUDP) port() int { return f.conn.LocalAddr().(*net.UDPAddr).Port }

func (f *fakeUDP) setMode(mode string) {
	f.mu.Lock()
	f.mode = mode
	f.mu.Unlock()
}

func (f *fakeUDP) datagrams() [][]byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([][]byte{}, f.received...)
}

func (f *fakeUDP) run() {
	udpKey := deriveKey(testKey, infoUDP)
	buf := make([]byte, 65535)
	for {
		n, address, err := f.conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		data := append([]byte{}, buf[:n]...)
		f.mu.Lock()
		f.received = append(f.received, data)
		mode := f.mode
		f.mu.Unlock()
		if mode == "silent" {
			continue
		}
		if bytes.HasPrefix(data, []byte("SSN2")) {
			if !bytes.Equal(data[4:20], kidBytes(testKey)) || !bytes.Equal(signUDP(udpKey, data[36:]), data[20:36]) {
				continue
			}
			if mode == "refuse" {
				_, _ = f.conn.WriteToUDP(encodeBinaryRefusal(Refusal{Status: 422, Reason: "units", Field: "altitude", Message: "metres"}), address)
				continue
			}
			for i := 1; i <= 2; i++ {
				item := other
				if mode == "advisory" && i == 2 {
					item = advisory
				}
				_, _ = f.conn.WriteToUDP(encodeBinaryReply(i, 2, []TrafficItem{item}), address)
			}
			continue
		}
		head, payload, _ := bytes.Cut(data, []byte("\n"))
		parts := strings.Fields(string(head))
		if len(parts) != 3 || parts[0] != "SSN1" || parts[1] != deriveKid(testKey) || b64url(signUDP(udpKey, payload)) != parts[2] {
			continue
		}
		if mode == "refuse" {
			_, _ = f.conn.WriteToUDP([]byte(`SSN1 ERR`+"\n"+`{"reason":"units","field":"altitude","message":"metres"}`), address)
			continue
		}
		row := fmt.Sprintf(`[["%s",%v,%v,%v,%d,30,90,1,"A",null,null,null,1500]]`, other.ID, other.Latitude, other.Longitude, *other.Altitude, other.LastUpdate)
		_, _ = f.conn.WriteToUDP([]byte("SSN1 OK 1/1\n"+row), address)
	}
}

// ---------------------------------------------------------------- set up

type stands struct {
	api    *fakeAPI
	udp    *fakeUDP
	client *Client
}

func setUp(t *testing.T, scenario ...answer) *stands {
	if len(scenario) == 0 {
		scenario = []answer{{status: 200, body: map[string]any{"accepted": true, "traffic": []TrafficItem{other}}}}
	}
	s := &stands{api: newFakeAPI(t, scenario...), udp: newFakeUDP(t)}
	client, err := NewClient(testKey, WithBaseURL(s.api.server.URL), WithUDPAddress("127.0.0.1", s.udp.port()),
		WithUDPReplyTimeout(500*time.Millisecond), WithMinInterval(200*time.Millisecond))
	if err != nil {
		t.Fatal(err)
	}
	client.backoff = func(int) time.Duration { return 10 * time.Millisecond }
	t.Cleanup(func() { _ = client.Close() })
	s.client = client
	return s
}

var ctx = context.Background()

// ---------------------------------------------------------------- tests

func TestKeyPrefixPicksTheAddresses(t *testing.T) {
	c, err := NewClient(testKey)
	if err != nil {
		t.Fatal(err)
	}
	if c.BaseURL() != "https://sandbox-api.safesky-network.com" {
		t.Errorf("sandbox base url: %s", c.BaseURL())
	}
	if host, port := c.UDPAddress(); host != "sandbox-udp.safesky-network.com" || port != 52100 {
		t.Errorf("sandbox udp: %s:%d", host, port)
	}
	live, err := NewClient("ssn_live_x")
	if err != nil {
		t.Fatal(err)
	}
	if host, port := live.UDPAddress(); host != "udp.safesky-network.com" || port != 52100 {
		t.Errorf("live udp: %s:%d", host, port)
	}
	if live.BaseURL() != "https://api.safesky-network.com" {
		t.Errorf("live base url: %s", live.BaseURL())
	}
	var validation *ValidationError
	if _, err := NewClient("sk_live_enterprise"); !errors.As(err, &validation) {
		t.Errorf("an enterprise key must be refused, got %v", err)
	}
	if _, err := NewClient(testKey, WithUDPLayout("json")); !errors.As(err, &validation) {
		t.Errorf("an unknown layout must be refused, got %v", err)
	}
}

func TestHostHeaderKeepsOnlyANonDefaultPort(t *testing.T) {
	for raw, want := range map[string]string{
		"https://api.example.com": "api.example.com", "https://api.example.com:443": "api.example.com",
		"http://localhost:8090": "localhost:8090", "http://[::1]:8090": "[::1]:8090", "http://h:80": "h",
	} {
		c, err := NewClient(testKey, WithBaseURL(raw))
		if err != nil {
			t.Fatal(err)
		}
		if c.host != want {
			t.Errorf("%s: got %s, want %s", raw, c.host, want)
		}
	}
}

func TestHTTPSPositionIsSignedAndReturnsTraffic(t *testing.T) {
	s := setUp(t)
	result, err := s.client.SendPosition(ctx, position("unit-1"), Via(HTTPS), WithRadius(5000))
	if err != nil {
		t.Fatal(err)
	}
	if result.Accepted == nil || !*result.Accepted || result.Transport != HTTPS {
		t.Errorf("accepted: %+v", result)
	}
	if len(result.Traffic) != 1 || result.Traffic[0].ID != "SN0123456789" || *result.Traffic[0].Distance != 1500 {
		t.Errorf("traffic: %+v", result.Traffic)
	}
	seen := s.api.requests()
	if len(seen) != 1 || !seen[0].signedOK {
		t.Fatalf("requests: %+v", seen)
	}
	if seen[0].query != "radius=5000" || seen[0].method != "POST" || seen[0].path != "/v1/positions" {
		t.Errorf("request: %+v", seen[0])
	}
	body := seen[0].json.(map[string]any)
	if body["aircraft_type"] != "MOTORPLANE" || body["status"] != "AIRBORNE" {
		t.Errorf("body: %v", body)
	}
	if ts, ok := body["last_update"].(float64); !ok || ts != float64(int64(ts)) || ts < 1.7e9 {
		t.Errorf("last_update must be whole seconds of now: %v", body["last_update"])
	}
	if _, present := body["vertical_rate"]; present {
		t.Error("an optional field left empty must not be sent")
	}
}

func TestHTTPSAdvisoriesComeApartFromTheTraffic(t *testing.T) {
	s := setUp(t,
		answer{status: 200, body: map[string]any{"accepted": true, "traffic": []TrafficItem{other}, "advisories": []any{advisoryJSON}}},
		answer{status: 200, body: map[string]any{"traffic": []TrafficItem{other}, "advisories": []any{advisoryJSON}, "limits": map[string]any{"radius": 20000}}})
	result, err := s.client.SendPosition(ctx, position("unit-1"), Via(HTTPS))
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Traffic) != 1 || result.Traffic[0].ID != other.ID || result.Traffic[0].Advisory != nil {
		t.Errorf("traffic: %+v", result.Traffic)
	}
	if len(result.Advisories) != 1 || result.Advisories[0].ID != "SA7C1E2B9D40" || !result.Advisories[0].IsAdvisory() {
		t.Fatalf("advisories: %+v", result.Advisories)
	}
	a := result.Advisories[0].Advisory
	if a == nil || a.Radius != 450 || a.Remarks != "Inspection of the bridge, 2 drones" || a.Area["type"] != "Polygon" {
		t.Errorf("advisory object: %+v", a)
	}
	if *result.Advisories[0].Altitude != 120 || result.Advisories[0].CallSign != "Bridge inspection" {
		t.Errorf("advisory item: %+v", result.Advisories[0])
	}
	traffic, err := s.client.Traffic(ctx, 50.69, 4.39, 3000)
	if err != nil {
		t.Fatal(err)
	}
	if len(traffic.Traffic) != 1 || len(traffic.Advisories) != 1 || traffic.Advisories[0].Advisory == nil ||
		traffic.Advisories[0].Advisory.Radius != 450 || traffic.Limits["radius"] != float64(20000) {
		t.Errorf("traffic result: %+v", traffic)
	}
}

func TestAnOlderServerMixingAdvisoriesIntoTheTrafficIsSplitTheSameWay(t *testing.T) {
	lowerCase := advisory
	lowerCase.TransponderType = "Advisory"
	s := setUp(t,
		answer{status: 200, body: map[string]any{"accepted": true, "traffic": []TrafficItem{other, lowerCase}}},
		answer{status: 200, body: map[string]any{"traffic": []TrafficItem{advisory, other}, "limits": map[string]any{}}})
	result, err := s.client.SendPosition(ctx, position("unit-1"), Via(HTTPS))
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Traffic) != 1 || result.Traffic[0].ID != other.ID {
		t.Errorf("traffic: %+v", result.Traffic)
	}
	if len(result.Advisories) != 1 || result.Advisories[0].ID != advisory.ID || result.Advisories[0].Advisory != nil {
		t.Errorf("advisories: %+v", result.Advisories)
	}
	// A position skipped by the cadence repeats the last traffic and the last advisories.
	again, err := s.client.SendPosition(ctx, position("unit-1"), Via(HTTPS))
	if err != nil {
		t.Fatal(err)
	}
	if !again.Skipped || len(again.Traffic) != 1 || len(again.Advisories) != 1 || again.Advisories[0].ID != advisory.ID {
		t.Errorf("skipped: %+v", again)
	}
	traffic, err := s.client.Traffic(ctx, 50.69, 4.39, 3000)
	if err != nil {
		t.Fatal(err)
	}
	if len(traffic.Traffic) != 1 || traffic.Traffic[0].ID != other.ID || len(traffic.Advisories) != 1 {
		t.Errorf("traffic result: %+v", traffic)
	}
	if len(s.api.requests()) != 2 {
		t.Errorf("the skipped position must not be sent: %d requests", len(s.api.requests()))
	}
}

func TestARefusalIsReturnedWithItsReasonAndIsNotRetried(t *testing.T) {
	s := setUp(t, answer{status: 422, body: map[string]any{"reason": "units", "field": "altitude", "message": "metres AMSL"}})
	_, err := s.client.SendPosition(ctx, position("unit-1"), Via(HTTPS))
	var refused *RefusedError
	if !errors.As(err, &refused) {
		t.Fatalf("want a refusal, got %v", err)
	}
	if refused.Reason != "units" || refused.Status != 422 || refused.Field != "altitude" || refused.Message != "metres AMSL" {
		t.Errorf("refusal: %+v", refused.Refusal)
	}
	var base Error
	if !errors.As(err, &base) {
		t.Error("a refusal is an Error of the library")
	}
	if n := len(s.api.requests()); n != 1 {
		t.Errorf("a refusal must not be retried: %d requests", n)
	}
}

func Test429WaitsAsAskedThenSucceedsWithANewNonce(t *testing.T) {
	s := setUp(t,
		answer{status: 429, headers: map[string]string{"Retry-After": "1"}, body: map[string]any{"reason": "rate", "field": nil, "message": "slow down"}},
		answer{status: 200, body: map[string]any{"traffic": []any{}, "limits": map[string]any{"max_radius": 50000}}})
	started := time.Now()
	result, err := s.client.Traffic(ctx, 50.69, 4.39, 3000)
	if err != nil {
		t.Fatal(err)
	}
	if time.Since(started) < time.Second {
		t.Errorf("the client must wait Retry-After, waited %s", time.Since(started))
	}
	seen := s.api.requests()
	if len(seen) != 2 || !seen[1].signedOK {
		t.Errorf("the retry must be signed with a new nonce: %+v", seen)
	}
	if result.Limits["max_radius"] != float64(50000) || len(result.Traffic) != 0 {
		t.Errorf("result: %+v", result)
	}
	if seen[0].query != "lat=50.69&lng=4.39&radius=3000" {
		t.Errorf("query: %s", seen[0].query)
	}
}

func Test429ThatPersistsReturnsRateLimited(t *testing.T) {
	s := setUp(t, answer{status: 429, headers: map[string]string{"Retry-After": "0"}, body: map[string]any{"reason": "rate", "field": nil, "message": "slow down"}})
	_, err := s.client.Traffic(ctx, 50.69, 4.39, 0)
	var limited *RateLimitedError
	if !errors.As(err, &limited) {
		t.Fatalf("want rate limited, got %v", err)
	}
	if limited.RetryAfter == nil || *limited.RetryAfter != 0 || limited.Reason != "rate" {
		t.Errorf("rate limited: %+v", limited)
	}
	var refused *RefusedError
	if !errors.As(err, &refused) || refused.Status != 429 {
		t.Error("rate limited is a kind of refusal")
	}
	if n := len(s.api.requests()); n != s.client.cfg.maxRetries+1 {
		t.Errorf("got %d requests, want %d", n, s.client.cfg.maxRetries+1)
	}
}

func TestServerErrorsAreRetriedThenGiveATransportError(t *testing.T) {
	s := setUp(t,
		answer{status: 503, body: map[string]any{"reason": "unavailable"}},
		answer{status: 200, body: map[string]any{"traffic": []any{}, "limits": map[string]any{}}})
	if _, err := s.client.Traffic(ctx, 50.69, 4.39, 0); err != nil {
		t.Fatalf("a 503 then a success: %v", err)
	}
	s = setUp(t, answer{status: 502, body: "bad gateway"})
	_, err := s.client.Traffic(ctx, 50.69, 4.39, 0)
	var transport *TransportError
	if !errors.As(err, &transport) || transport.Status != 502 {
		t.Fatalf("want a transport error, got %v", err)
	}
	if n := len(s.api.requests()); n != 4 {
		t.Errorf("got %d requests, want 4", n)
	}
}

func TestBoxQuery(t *testing.T) {
	s := setUp(t, answer{status: 200, body: map[string]any{"traffic": []any{}, "limits": map[string]any{}}})
	if _, err := s.client.TrafficInBox(ctx, 50.6, 4.3, 50.9, 4.6, AltitudeMax(3000)); err != nil {
		t.Fatal(err)
	}
	if q := s.api.requests()[0].query; q != "bbox=4.3,50.6,4.6,50.9&altitude_max=3000" {
		t.Errorf("query: %s", q)
	}
}

func TestOwnIdsStayOutOfATrafficQuery(t *testing.T) {
	s := setUp(t,
		answer{status: 200, body: map[string]any{"traffic": []any{}, "limits": map[string]any{}}},
		answer{status: 200, body: map[string]any{"traffic": []any{}, "limits": map[string]any{}}})
	if _, err := s.client.Traffic(ctx, 50.69, 4.39, 3000, OwnIds("OO-ABC")); err != nil {
		t.Fatal(err)
	}
	if q := s.api.requests()[0].query; !strings.HasSuffix(q, "&id=OO-ABC") {
		t.Errorf("query: %s", q)
	}
	if _, err := s.client.TrafficInBox(ctx, 50.6, 4.3, 50.9, 4.6, OwnIds("OO-ABC", "OO-DEF")); err != nil {
		t.Fatal(err)
	}
	if q := s.api.requests()[1].query; q != "bbox=4.3,50.6,4.6,50.9&id=OO-ABC,OO-DEF" {
		t.Errorf("query: %s", q)
	}
	many := make([]string, 51)
	for i := range many {
		many[i] = fmt.Sprintf("A%d", i)
	}
	var validation *ValidationError
	if _, err := s.client.Traffic(ctx, 50.69, 4.39, 0, OwnIds(many...)); !errors.As(err, &validation) {
		t.Errorf("51 ids: want a validation error, got %v", err)
	}
	if _, err := s.client.Traffic(ctx, 50.69, 4.39, 0, OwnIds("has,comma")); !errors.As(err, &validation) {
		t.Errorf("an id with a comma: want a validation error, got %v", err)
	}
	if n := len(s.api.requests()); n != 2 {
		t.Errorf("got %d requests, want 2: a refused query sends nothing", n)
	}
}

func TestGzippedAnswersAreRead(t *testing.T) {
	many := make([]TrafficItem, 40)
	for i := range many {
		many[i] = other
	}
	s := setUp(t, answer{status: 200, body: map[string]any{"traffic": many, "limits": map[string]any{"max_aircraft": 300}}})
	result, err := s.client.Traffic(ctx, 50.69, 4.39, 0)
	if err != nil {
		t.Fatal(err)
	}
	if len(result.Traffic) != 40 || result.Traffic[39].AircraftType != "GLIDER" {
		t.Errorf("got %d aircraft", len(result.Traffic))
	}
}

func TestLargeBatchIsGzippedAndSplitBy500(t *testing.T) {
	s := setUp(t, answer{status: 200, body: func(request any) any {
		batch := request.([]any)
		return map[string]any{"accepted": true, "accepted_count": len(batch) - 1, "refused": []any{map[string]any{
			"index": 0, "id": batch[0].(map[string]any)["id"], "reason": "cadence", "field": nil, "message": ""}}}
	}})
	positions := make([]Position, 620)
	for i := range positions {
		positions[i] = position(fmt.Sprintf("fleet-%d", i))
	}
	result, err := s.client.SendPositions(ctx, positions)
	if err != nil {
		t.Fatal(err)
	}
	seen := s.api.requests()
	if len(seen) != 2 || len(seen[0].json.([]any)) != 500 || len(seen[1].json.([]any)) != 120 {
		t.Fatalf("batches: %d", len(seen))
	}
	if !seen[0].gzip || !seen[1].gzip || !seen[0].signedOK || !seen[1].signedOK {
		t.Error("both batches must be gzipped and signed over the gzipped bytes")
	}
	if result.AcceptedCount != 618 || len(result.Refused) != 2 || result.Refused[0].Index != 0 || result.Refused[1].Index != 500 {
		t.Errorf("result: %+v", result)
	}
	if result.Refused[1].ID != "fleet-500" || result.Refused[1].Reason != "cadence" {
		t.Errorf("refused: %+v", result.Refused[1])
	}
}

func TestUDPBinaryCollectsEveryReplyDatagram(t *testing.T) {
	s := setUp(t)
	result, err := s.client.SendPosition(ctx, position("unit-1"))
	if err != nil {
		t.Fatal(err)
	}
	if result.Accepted == nil || !*result.Accepted || result.Transport != UDP {
		t.Errorf("result: %+v", result)
	}
	if len(result.Traffic) != 2 || *result.Traffic[0].Distance != 1500 {
		t.Errorf("traffic: %+v", result.Traffic)
	}
	if got := s.udp.datagrams(); len(got) != 1 || !bytes.HasPrefix(got[0], []byte("SSN2")) {
		t.Errorf("datagrams: %q", got)
	}
}

func TestUDPReplyWithAnAdvisoryIsSplit(t *testing.T) {
	s := setUp(t)
	s.udp.setMode("advisory")
	result, err := s.client.SendPosition(ctx, position("unit-1"))
	if err != nil {
		t.Fatal(err)
	}
	if result.Accepted == nil || !*result.Accepted || result.Transport != UDP {
		t.Errorf("result: %+v", result)
	}
	if len(result.Traffic) != 1 || result.Traffic[0].ID != other.ID {
		t.Errorf("traffic: %+v", result.Traffic)
	}
	if len(result.Advisories) != 1 || result.Advisories[0].ID != advisory.ID || result.Advisories[0].TransponderType != "ADVISORY" ||
		result.Advisories[0].Advisory != nil || *result.Advisories[0].Distance != 3100 {
		t.Errorf("advisories: %+v", result.Advisories)
	}
	s.udp.setMode("silent")
	quiet, err := s.client.SendPosition(ctx, position("quiet-1"))
	if err != nil {
		t.Fatal(err)
	}
	if quiet.Advisories == nil || len(quiet.Advisories) != 0 {
		t.Errorf("an unanswered send has an empty advisories list, not nil: %+v", quiet)
	}
}

func TestUDPTextLayout(t *testing.T) {
	s := setUp(t)
	client, err := NewClient(testKey, WithUDPLayout(Text), WithUDPAddress("127.0.0.1", s.udp.port()),
		WithUDPReplyTimeout(500*time.Millisecond))
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	result, err := client.SendPosition(ctx, position("text-1"))
	if err != nil {
		t.Fatal(err)
	}
	if result.Accepted == nil || len(result.Traffic) != 1 || result.Traffic[0].AircraftType != "GLIDER" {
		t.Errorf("result: %+v", result)
	}
	if got := s.udp.datagrams(); len(got) != 1 || !bytes.HasPrefix(got[0], []byte("SSN1 ")) {
		t.Errorf("datagrams: %q", got)
	}
}

func TestUDPSilenceIsNotAnError(t *testing.T) {
	s := setUp(t)
	s.udp.setMode("silent")
	result, err := s.client.SendPosition(ctx, position("quiet-1"))
	if err != nil {
		t.Fatal(err)
	}
	if result.Accepted != nil || len(result.Traffic) != 0 || result.Skipped {
		t.Errorf("result: %+v", result)
	}
}

func TestUDPRefusalIsReturned(t *testing.T) {
	s := setUp(t)
	s.udp.setMode("refuse")
	_, err := s.client.SendPosition(ctx, position("refused-1"))
	var refused *RefusedError
	if !errors.As(err, &refused) || refused.Reason != "units" || refused.Status != 422 {
		t.Fatalf("want a refusal, got %v", err)
	}
	text, err := NewClient(testKey, WithUDPLayout(Text), WithUDPAddress("127.0.0.1", s.udp.port()))
	if err != nil {
		t.Fatal(err)
	}
	defer text.Close()
	_, err = text.SendPosition(ctx, position("refused-2"))
	if !errors.As(err, &refused) || refused.Reason != "units" || refused.Status != 400 || refused.Field != "altitude" {
		t.Fatalf("want a text refusal with status 400, got %v", err)
	}
}

func TestPositionsFasterThanTheCadenceAreNotSent(t *testing.T) {
	s := setUp(t)
	first, err := s.client.SendPosition(ctx, position("fast-1"))
	if err != nil {
		t.Fatal(err)
	}
	second, err := s.client.SendPosition(ctx, position("fast-1"))
	if err != nil {
		t.Fatal(err)
	}
	if first.Skipped || !second.Skipped || len(second.Traffic) != len(first.Traffic) || second.Accepted != nil {
		t.Errorf("first %+v, second %+v", first, second)
	}
	if n := len(s.udp.datagrams()); n != 1 {
		t.Errorf("got %d datagrams, want 1", n)
	}
	time.Sleep(1050 * time.Millisecond) // last_update must move on by a second as well
	third, err := s.client.SendPosition(ctx, position("fast-1"))
	if err != nil || third.Skipped {
		t.Errorf("third: %+v, %v", third, err)
	}
}

func TestTypesTheAPIRefusesAreCaughtBeforeSending(t *testing.T) {
	s := setUp(t)
	drone := position("drone-1")
	drone.AircraftType = "UAV" // a drone sends its position like any other aircraft (specification 4.4)
	if err := drone.Validate(); err != nil {
		t.Errorf("UAV must be accepted, got %v", err)
	}
	for _, kind := range []string{"MILITARY", "STATIC_OBJECT", "SLACKLINE"} {
		p := position("unit-1")
		p.AircraftType = kind
		var validation *ValidationError
		if _, err := s.client.SendPosition(ctx, p); !errors.As(err, &validation) || validation.Field != "aircraft_type" {
			t.Errorf("%s: got %v", kind, err)
		}
	}
	for name, change := range map[string]func(*Position){
		"id with a space": func(p *Position) { p.ID = "a b" }, "long id": func(p *Position) { p.ID = strings.Repeat("x", 21) },
		"latitude": func(p *Position) { p.Latitude = 91 }, "status": func(p *Position) { p.Status = "FLYING" },
		"rf_ids": func(p *Position) { p.RfIDs = []string{"a", "b", "c", "d"} }, "call sign": func(p *Position) { p.CallSign = "é" },
	} {
		p := position("unit-1")
		change(&p)
		if err := p.Validate(); err == nil {
			t.Errorf("%s must be refused", name)
		}
	}
	if n := len(s.udp.datagrams()); n != 0 {
		t.Errorf("nothing must be sent, got %d datagrams", n)
	}
}

func TestACertificateFailureIsNotRetriedAndSaysHowToFixIt(t *testing.T) {
	server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	server.Config.ErrorLog = log.New(io.Discard, "", 0) // the refused handshake is expected
	server.StartTLS()
	defer server.Close()
	client, err := NewClient(testKey, WithBaseURL(server.URL))
	if err != nil {
		t.Fatal(err)
	}
	client.backoff = func(int) time.Duration { return time.Hour } // a retry would hang the test
	_, err = client.Traffic(ctx, 50.69, 4.39, 0)
	var transport *TransportError
	if !errors.As(err, &transport) || !strings.Contains(err.Error(), "certificate") || !strings.Contains(err.Error(), "ca-certificates") {
		t.Fatalf("want a certificate transport error, got %v", err)
	}
}

func TestACancelledContextStopsTheUDPWait(t *testing.T) {
	s := setUp(t)
	s.udp.setMode("silent")
	c, cancel := context.WithTimeout(ctx, 50*time.Millisecond)
	defer cancel()
	started := time.Now()
	_, err := s.client.SendPosition(c, position("cancel-1"))
	if !errors.Is(err, context.DeadlineExceeded) || time.Since(started) > 400*time.Millisecond {
		t.Errorf("got %v after %s", err, time.Since(started))
	}
}

func TestConcurrentSendsAreSafe(t *testing.T) {
	s := setUp(t)
	var wg sync.WaitGroup
	for i := range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := s.client.SendPosition(ctx, position(fmt.Sprintf("many-%d", i))); err != nil {
				t.Error(err)
			}
		}()
	}
	wg.Wait()
	if n := len(s.udp.datagrams()); n != 8 {
		t.Errorf("got %d datagrams, want 8", n)
	}
}
