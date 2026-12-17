package safeskynetwork

// The SafeSky Network API client (API specification 4.7).

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	mathrand "math/rand/v2"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Addresses of the API for one kind of key.
type Addresses struct {
	BaseURL string
	UDPHost string
	UDPPort int
}

// Addresses per kind of key (specification 8.2 and 8.3). The prefix of the key picks one.
var (
	Sandbox    = Addresses{BaseURL: "https://sandbox-api.safesky-network.com", UDPHost: "sandbox-udp.safesky-network.com", UDPPort: 52100}
	Production = Addresses{BaseURL: "https://api.safesky-network.com", UDPHost: "udp.safesky-network.com", UDPPort: 52100}
)

// MaxTrafficIds is how many of your own aircraft one traffic query may leave out (API: GET /v1/traffic, id).
const MaxTrafficIds = 50

const (
	maxBatch       = 500
	gzipAboveBytes = 1024
	maxAnswerBytes = 16 << 20
	maxRetryAfter  = 300 * time.Second
)

type config struct {
	transport       Transport
	udpLayout       UDPLayout
	baseURL         string
	udpHost         string
	udpPort         int
	timeout         time.Duration
	udpReplyTimeout time.Duration
	maxRetries      int
	minInterval     time.Duration
	httpClient      *http.Client
	link            LinkSupervision
}

// Option configures a Client.
type Option func(*config)

// WithTransport sets the transport SendPosition uses unless a call says otherwise: UDP (the default, for
// devices in the air) or HTTPS (for servers).
func WithTransport(t Transport) Option { return func(c *config) { c.transport = t } }

// WithUDPLayout sets the UDP layout: Binary (the default, the smallest datagram) or Text (readable, for
// debugging).
func WithUDPLayout(l UDPLayout) Option { return func(c *config) { c.udpLayout = l } }

// WithBaseURL overrides the HTTPS address, for example http://localhost:8090 for a local API.
func WithBaseURL(baseURL string) Option { return func(c *config) { c.baseURL = baseURL } }

// WithUDPAddress overrides the UDP address.
func WithUDPAddress(host string, port int) Option {
	return func(c *config) { c.udpHost, c.udpPort = host, port }
}

// WithTimeout sets how long to wait for an HTTPS answer, 10 seconds by default.
func WithTimeout(d time.Duration) Option { return func(c *config) { c.timeout = d } }

// WithUDPReplyTimeout sets how long to wait for the UDP replies, 1.5 seconds by default.
func WithUDPReplyTimeout(d time.Duration) Option { return func(c *config) { c.udpReplyTimeout = d } }

// WithMaxRetries sets the retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error, 3 by
// default.
func WithMaxRetries(n int) Option { return func(c *config) { c.maxRetries = n } }

// WithMinInterval sets the time between two positions of the same aircraft, 1 second by default. Faster
// positions are not sent.
func WithMinInterval(d time.Duration) Option { return func(c *config) { c.minInterval = d } }

// WithHTTPClient sets the HTTP client used for HTTPS, for example to use a proxy or your own certificate
// store. Its Timeout, if any, applies on top of WithTimeout.
func WithHTTPClient(h *http.Client) Option { return func(c *config) { c.httpClient = h } }

type lastSent struct {
	at         time.Duration // on the client's monotonic clock
	lastUpdate int64
	traffic    []TrafficItem
	advisories []TrafficItem
}

// Client is a client for one API key. It is safe for concurrent use: UDP sends go one at a time, and a newer
// position of an aircraft replaces one still waiting. Call Close when done.
type Client struct {
	key     string
	kid     string
	httpKey []byte
	udpKey  []byte

	baseURL  string
	host     string // the Host header, as signed
	udpHost  string
	udpPort  int
	cfg      config
	http     *http.Client
	ownsHTTP bool
	backoff  func(attempt int) time.Duration

	mu       sync.Mutex // guards last and observer
	last     map[string]lastSent
	observer LinkObserver

	udpMu sync.Mutex // serialises UDP sends and guards udp
	udp   udpTransport
	link  *linkSupervisor

	waitMu  sync.Mutex // guards waiting and tickets
	waiting map[string]uint64
	tickets uint64

	// Seams for the shared link scenarios: the monotonic clock, the transport and the backoff jitter.
	clock            func() time.Duration
	transportFactory func(host string, port int) udpTransport
	jitter           func(upTo time.Duration) time.Duration
}

// NewClient creates a client for an API key from the SafeSky Network Developer Portal: ssn_test_ (sandbox) or
// ssn_live_ (live Network). The prefix picks the addresses.
func NewClient(key string, opts ...Option) (*Client, error) {
	var addresses Addresses
	switch {
	case strings.HasPrefix(key, "ssn_test_"):
		addresses = Sandbox
	case strings.HasPrefix(key, "ssn_live_"):
		addresses = Production
	default:
		return nil, &ValidationError{Field: "key", Message: "a SafeSky Network API key starts with ssn_test_ or ssn_live_"}
	}
	cfg := config{
		transport: UDP, udpLayout: Binary, baseURL: addresses.BaseURL, udpHost: addresses.UDPHost,
		udpPort: addresses.UDPPort, timeout: 10 * time.Second, udpReplyTimeout: 1500 * time.Millisecond,
		maxRetries: 3, minInterval: time.Second, link: DefaultLinkSupervision(),
	}
	for _, opt := range opts {
		opt(&cfg)
	}
	if cfg.transport != UDP && cfg.transport != HTTPS {
		return nil, &ValidationError{Field: "transport", Message: "udp or https"}
	}
	if cfg.udpLayout != Binary && cfg.udpLayout != Text {
		return nil, &ValidationError{Field: "udp_layout", Message: "binary or text"}
	}
	if err := cfg.link.validate(); err != nil {
		return nil, err
	}
	base := strings.TrimRight(cfg.baseURL, "/")
	u, err := url.Parse(base)
	if err != nil || (u.Scheme != "https" && u.Scheme != "http") || u.Host == "" {
		return nil, &ValidationError{Field: "base_url", Message: "an http or https address, for example https://sandbox-api.safesky-network.com"}
	}
	started := time.Now()
	c := &Client{
		key: key, kid: deriveKid(key), httpKey: deriveKey(key, infoHTTP), udpKey: deriveKey(key, infoUDP),
		baseURL: base, host: hostHeader(u), udpHost: cfg.udpHost, udpPort: cfg.udpPort, cfg: cfg,
		http: cfg.httpClient, backoff: backoff, last: map[string]lastSent{},
		link: newLinkSupervisor(cfg.link), waiting: map[string]uint64{},
		clock:            func() time.Duration { return time.Since(started) },
		transportFactory: newDatagramTransport,
		jitter: func(upTo time.Duration) time.Duration {
			if upTo <= 0 {
				return 0
			}
			return time.Duration(mathrand.Float64() * float64(upTo))
		},
	}
	if c.http == nil {
		c.http = &http.Client{Transport: http.DefaultTransport.(*http.Transport).Clone()}
		c.ownsHTTP = true
	}
	return c, nil
}

// hostHeader is the Host header as sent: the host, with the port when it is not the default one.
func hostHeader(u *url.URL) string {
	host, port := u.Hostname(), u.Port()
	if strings.Contains(host, ":") {
		host = "[" + host + "]"
	}
	if port == "" || (u.Scheme == "https" && port == "443") || (u.Scheme == "http" && port == "80") {
		return host
	}
	return host + ":" + port
}

// BaseURL is the HTTPS address the client uses.
func (c *Client) BaseURL() string { return c.baseURL }

// UDPAddress is the UDP address the client uses, as host and port.
func (c *Client) UDPAddress() (string, int) { return c.udpHost, c.udpPort }

// Kid is the key identifier derived from the key. The key itself never travels.
func (c *Client) Kid() string { return c.kid }

// ------------------------------------------------------------ call options

type sendConfig struct {
	transport     Transport
	radius        *int
	altitudeDelta *int
}

// SendOption tunes one SendPosition call.
type SendOption func(*sendConfig)

// Via sends this position over the given transport instead of the client's default.
func Via(t Transport) SendOption { return func(s *sendConfig) { s.transport = t } }

// WithRadius sets the radius of the traffic returned over HTTPS, in metres (100 to 50000, 20000 by default).
func WithRadius(metres int) SendOption { return func(s *sendConfig) { s.radius = &metres } }

// WithAltitudeDelta sets the altitude window of the traffic returned over HTTPS, in metres above and below
// the position (600 by default).
func WithAltitudeDelta(metres int) SendOption {
	return func(s *sendConfig) { s.altitudeDelta = &metres }
}

type trafficConfig struct {
	altitudeMin, altitudeMax *int
	ids                      []string
}

// TrafficOption tunes one Traffic or TrafficInBox call.
type TrafficOption func(*trafficConfig)

// AltitudeMin keeps the aircraft at or above this altitude, metres above mean sea level.
func AltitudeMin(metres int) TrafficOption { return func(t *trafficConfig) { t.altitudeMin = &metres } }

// AltitudeMax keeps the aircraft at or below this altitude, metres above mean sea level.
func AltitudeMax(metres int) TrafficOption { return func(t *trafficConfig) { t.altitudeMax = &metres } }

// OwnIds lists the ids you publish your own aircraft under (one for an app, several for a batch, MaxTrafficIds
// at most): they stay out of the answer, as in the reply to a position, even while you are not publishing.
func OwnIds(ids ...string) TrafficOption { return func(t *trafficConfig) { t.ids = ids } }

// ------------------------------------------------------------ public calls

// SendPosition sends one position and returns the traffic around it.
//
// Over UDP, no answer is not an error: Accepted is then nil and the next position simply follows. A refusal
// returns a *RefusedError on both transports. WithRadius and WithAltitudeDelta tune the traffic returned over
// HTTPS. A position that is invalid returns a *ValidationError and nothing is sent.
func (c *Client) SendPosition(ctx context.Context, p Position, opts ...SendOption) (*SendResult, error) {
	s := sendConfig{transport: c.cfg.transport}
	for _, opt := range opts {
		opt(&s)
	}
	if s.transport != UDP && s.transport != HTTPS {
		return nil, &ValidationError{Field: "transport", Message: "udp or https"}
	}
	p = p.stamped()
	if err := p.Validate(); err != nil {
		return nil, err
	}
	if traffic, advisories, skip := c.skip(p); skip {
		result := &SendResult{Traffic: traffic, Advisories: advisories, Transport: s.transport, Skipped: true}
		if s.transport == UDP {
			result.Link = c.linkStatus()
		}
		return result, nil
	}
	var result *SendResult
	if s.transport == UDP {
		r, err := c.sendUDP(ctx, p)
		if err != nil {
			return nil, err
		}
		if r.Skipped {
			return r, nil // replaced by a newer position of the same aircraft: nothing was sent
		}
		result = r
	} else {
		q := query{}
		q.addInt("radius", s.radius)
		q.addInt("altitude_delta", s.altitudeDelta)
		var answer struct {
			Accepted   bool          `json:"accepted"`
			Traffic    []TrafficItem `json:"traffic"`
			Advisories []TrafficItem `json:"advisories"`
		}
		if err := c.request(ctx, http.MethodPost, "/v1/positions", q.String(), p, &answer); err != nil {
			return nil, err
		}
		aircraft, advisories := splitAdvisories(answer.Traffic, answer.Advisories)
		result = &SendResult{Accepted: &answer.Accepted, Traffic: aircraft, Advisories: advisories, Transport: HTTPS}
	}
	c.mu.Lock()
	c.last[p.ID] = lastSent{at: c.clock(), lastUpdate: p.LastUpdate, traffic: result.Traffic, advisories: result.Advisories}
	c.mu.Unlock()
	return result, nil
}

// SendPositions sends the positions of several aircraft your app tracks, over HTTPS, in batches of at most
// 500. One refused position never fails the others: it is listed in Refused with its index in positions.
func (c *Client) SendPositions(ctx context.Context, positions []Position) (*BatchResult, error) {
	stamped := make([]Position, len(positions))
	for i, p := range positions {
		stamped[i] = p.stamped()
		if err := stamped[i].Validate(); err != nil {
			return nil, err
		}
	}
	result := &BatchResult{Refused: []BatchRefusal{}}
	for start := 0; start < len(stamped); start += maxBatch {
		chunk := stamped[start:min(start+maxBatch, len(stamped))]
		var answer struct {
			AcceptedCount int            `json:"accepted_count"`
			Refused       []BatchRefusal `json:"refused"`
		}
		if err := c.request(ctx, http.MethodPost, "/v1/positions", "", chunk, &answer); err != nil {
			return nil, err
		}
		result.AcceptedCount += answer.AcceptedCount
		for _, r := range answer.Refused {
			r.Index += start
			result.Refused = append(result.Refused, r)
		}
	}
	return result, nil
}

// Traffic returns the traffic around a point. radius is in metres; 0 lets the API apply its default.
func (c *Client) Traffic(ctx context.Context, latitude, longitude float64, radius int, opts ...TrafficOption) (*TrafficResult, error) {
	q := query{}
	q.add("lat", formatFloat(latitude))
	q.add("lng", formatFloat(longitude))
	if radius != 0 {
		q.addInt("radius", &radius)
	}
	return c.traffic(ctx, q, opts)
}

// TrafficInBox returns the traffic in a bounding box (of any size).
func (c *Client) TrafficInBox(ctx context.Context, minLatitude, minLongitude, maxLatitude, maxLongitude float64, opts ...TrafficOption) (*TrafficResult, error) {
	q := query{}
	q.add("bbox", strings.Join([]string{formatFloat(minLongitude), formatFloat(minLatitude),
		formatFloat(maxLongitude), formatFloat(maxLatitude)}, ","))
	return c.traffic(ctx, q, opts)
}

// Health returns the API's public health answer. It needs no signature.
func (c *Client) Health(ctx context.Context) (map[string]any, error) {
	const op = "GET /v1/network/health"
	ctx, cancel := context.WithTimeout(ctx, c.cfg.timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.baseURL+"/v1/network/health", nil)
	if err != nil {
		return nil, &TransportError{Op: op, Err: err}
	}
	req.Host = c.host
	req.Header.Set("User-Agent", userAgent)
	req.Header.Set("Accept", "application/json")
	req.Header.Set("Accept-Encoding", "gzip")
	res, err := c.http.Do(req)
	if err != nil {
		return nil, transportError(op, err)
	}
	data, err := readAnswer(res)
	if err != nil {
		return nil, &TransportError{Op: op, Status: res.StatusCode, Err: err}
	}
	if res.StatusCode >= 400 {
		return nil, &TransportError{Op: op, Status: res.StatusCode, Err: fmt.Errorf("HTTP %d", res.StatusCode)}
	}
	answer := map[string]any{}
	if err := json.Unmarshal(data, &answer); err != nil {
		return nil, &TransportError{Op: op, Status: res.StatusCode, Err: fmt.Errorf("the answer is not JSON: %w", err)}
	}
	return answer, nil
}

// Close releases the UDP socket and the idle HTTPS connections. A later UDP send opens a new socket.
func (c *Client) Close() error {
	c.udpMu.Lock()
	defer c.udpMu.Unlock()
	if c.udp != nil {
		c.udp.close()
		c.udp = nil
	}
	if c.ownsHTTP {
		c.http.CloseIdleConnections()
	}
	return nil
}

// ------------------------------------------------------------ cadence

// skip returns the last traffic and advisories when this position must not be sent: same aircraft less than the
// minimum interval ago, or a fix that is not newer than the last one sent (the API would drop both).
func (c *Client) skip(p Position) (traffic, advisories []TrafficItem, skipped bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	last, ok := c.last[p.ID]
	if !ok {
		return nil, nil, false
	}
	if c.clock()-last.at < c.cfg.minInterval || p.LastUpdate <= last.lastUpdate {
		return orEmpty(last.traffic), orEmpty(last.advisories), true
	}
	return nil, nil, false
}

// ------------------------------------------------------------ HTTPS

type query []string

func (q *query) add(name, value string) { *q = append(*q, name+"="+escape(value)) }

func (q *query) addInt(name string, v *int) {
	if v != nil {
		q.add(name, strconv.Itoa(*v))
	}
}

func (q query) String() string { return strings.Join(q, "&") }

// escape percent encodes a query value, keeping letters, digits and _ . - ~ , as they are.
func escape(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		ch := s[i]
		if ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || strings.IndexByte("_.-~,", ch) >= 0 {
			b.WriteByte(ch)
		} else {
			fmt.Fprintf(&b, "%%%02X", ch)
		}
	}
	return b.String()
}

func formatFloat(x float64) string { return strconv.FormatFloat(x, 'f', -1, 64) }

// addIds adds the id query value, your own aircraft's ids joined with commas; no ids add nothing.
func addIds(q *query, ids []string) error {
	if len(ids) == 0 {
		return nil
	}
	if len(ids) > MaxTrafficIds {
		return &ValidationError{Field: "ids", Message: fmt.Sprintf("at most %d ids in one traffic query", MaxTrafficIds)}
	}
	for _, id := range ids {
		if id == "" || len(id) > 20 {
			return &ValidationError{Field: "ids", Message: "each id is 1 to 20 printable ASCII characters without spaces or commas"}
		}
		for i := 0; i < len(id); i++ {
			if id[i] <= 0x20 || id[i] >= 0x7f || id[i] == ',' {
				return &ValidationError{Field: "ids", Message: "each id is 1 to 20 printable ASCII characters without spaces or commas"}
			}
		}
	}
	q.add("id", strings.Join(ids, ","))
	return nil
}

func orEmpty(items []TrafficItem) []TrafficItem {
	if items == nil {
		return []TrafficItem{}
	}
	return items
}

func (c *Client) traffic(ctx context.Context, q query, opts []TrafficOption) (*TrafficResult, error) {
	var t trafficConfig
	for _, opt := range opts {
		opt(&t)
	}
	q.addInt("altitude_min", t.altitudeMin)
	q.addInt("altitude_max", t.altitudeMax)
	if err := addIds(&q, t.ids); err != nil {
		return nil, err
	}
	var answer struct {
		Traffic    []TrafficItem  `json:"traffic"`
		Advisories []TrafficItem  `json:"advisories"`
		Limits     map[string]any `json:"limits"`
	}
	if err := c.request(ctx, http.MethodGet, "/v1/traffic", q.String(), nil, &answer); err != nil {
		return nil, err
	}
	if answer.Limits == nil {
		answer.Limits = map[string]any{}
	}
	aircraft, advisories := splitAdvisories(answer.Traffic, answer.Advisories)
	return &TrafficResult{Traffic: aircraft, Advisories: advisories, Limits: answer.Limits}, nil
}

// newNonce is a random UUID, version 4.
func newNonce() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	h := hex.EncodeToString(b[:])
	return h[0:8] + "-" + h[8:12] + "-" + h[12:16] + "-" + h[16:20] + "-" + h[20:32]
}

// nowISO is the X-SS-Date format: ISO 8601 UTC with milliseconds, for example 2026-11-15T12:00:00.000Z.
func nowISO() string { return time.Now().UTC().Format("2006-01-02T15:04:05.000Z") }

// backoff gives 1, 2, 4 seconds and so on, at most 30, with jitter so that many devices do not retry
// together.
func backoff(attempt int) time.Duration {
	seconds := math.Min(math.Pow(2, float64(attempt)), 30) * (0.5 + mathrand.Float64()/2)
	return time.Duration(seconds * float64(time.Second))
}

func retryAfter(value string) *time.Duration {
	if value == "" {
		return nil
	}
	seconds, err := strconv.ParseFloat(strings.TrimSpace(value), 64)
	if err != nil || math.IsNaN(seconds) {
		return nil
	}
	d := time.Duration(math.Max(seconds, 0) * float64(time.Second))
	d = min(d, maxRetryAfter)
	return &d
}

func sleep(ctx context.Context, d time.Duration) error {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// certificateHint explains a certificate verification failure, which retrying will not fix.
func certificateHint(err error) (string, bool) {
	var verification *tls.CertificateVerificationError
	var unknown x509.UnknownAuthorityError
	var hostname x509.HostnameError
	var invalid x509.CertificateInvalidError
	var system x509.SystemRootsError
	if errors.As(err, &verification) || errors.As(err, &unknown) || errors.As(err, &hostname) ||
		errors.As(err, &invalid) || errors.As(err, &system) {
		return "The certificate of the API could not be verified. A system without a certificate store (a scratch " +
			"or distroless container image, for example) needs one: install the ca-certificates package, or point " +
			"SSL_CERT_FILE at a certificate bundle, or give the client your own with WithHTTPClient", true
	}
	return "", false
}

func transportError(op string, err error) *TransportError {
	hint, _ := certificateHint(err)
	return &TransportError{Op: op, Err: err, hint: hint}
}

func readAnswer(res *http.Response) ([]byte, error) {
	defer res.Body.Close()
	var body io.Reader = io.LimitReader(res.Body, maxAnswerBytes)
	if strings.Contains(strings.ToLower(res.Header.Get("Content-Encoding")), "gzip") {
		z, err := gzip.NewReader(body)
		if err != nil {
			return nil, err
		}
		defer z.Close()
		body = io.LimitReader(z, maxAnswerBytes)
	}
	return io.ReadAll(body)
}

func gzipBytes(data []byte) []byte {
	var buf bytes.Buffer
	z := gzip.NewWriter(&buf)
	_, _ = z.Write(data)
	_ = z.Close()
	return buf.Bytes()
}

// request sends one signed HTTPS request, with the retries, and decodes the JSON answer into out.
func (c *Client) request(ctx context.Context, method, path, rawQuery string, body any, out any) error {
	op := method + " " + path
	var raw []byte
	if body != nil {
		var err error
		if raw, err = json.Marshal(body); err != nil {
			return &ValidationError{Field: "body", Message: err.Error()}
		}
	}
	gzipped := len(raw) > gzipAboveBytes
	if gzipped {
		raw = gzipBytes(raw)
	}
	target := c.baseURL + path
	if rawQuery != "" {
		target += "?" + rawQuery
	}
	for attempt := 0; ; attempt++ {
		// A new date and nonce for every attempt: a nonce is accepted once.
		date, nonce := nowISO(), newNonce()
		canonical := canonicalRequest(method, path, rawQuery, c.host, date, nonce, raw)
		status, header, data, err := c.attempt(ctx, method, target, raw, body != nil, gzipped, map[string]string{
			"Authorization": authorizationHeader(c.kid, signHTTP(c.httpKey, canonical)),
			"X-SS-Date":     date, "X-SS-Nonce": nonce, "X-SS-Alg": algorithm,
		})
		var wait time.Duration
		switch {
		case err != nil:
			if ctx.Err() != nil {
				return &TransportError{Op: op, Err: ctx.Err()}
			}
			if hint, ok := certificateHint(err); ok {
				return &TransportError{Op: op, Err: err, hint: hint} // retrying will not help
			}
			if attempt >= c.cfg.maxRetries {
				return &TransportError{Op: op, Err: err}
			}
			wait = c.backoff(attempt)
		case status < 400:
			if out == nil || len(bytes.TrimSpace(data)) == 0 {
				return nil
			}
			if err := json.Unmarshal(data, out); err != nil {
				return &TransportError{Op: op, Status: status, Err: fmt.Errorf("the answer is not the expected JSON: %w", err)}
			}
			return nil
		default:
			refusal := refusalFrom(status, data)
			switch {
			case status == http.StatusTooManyRequests:
				after := retryAfter(header.Get("Retry-After"))
				if attempt >= c.cfg.maxRetries {
					return &RateLimitedError{RefusedError: RefusedError{Refusal: refusal}, RetryAfter: after}
				}
				if after != nil {
					wait = *after
				} else {
					wait = c.backoff(attempt)
				}
			case status == http.StatusBadGateway || status == http.StatusServiceUnavailable || status == http.StatusGatewayTimeout:
				if attempt >= c.cfg.maxRetries {
					return &TransportError{Op: op, Status: status, Err: fmt.Errorf("HTTP %d %s", status, refusal.Reason)}
				}
				wait = c.backoff(attempt)
			default:
				// Other refusals are final: retrying the same message would be refused again.
				return &RefusedError{Refusal: refusal}
			}
		}
		if err := sleep(ctx, wait); err != nil {
			return &TransportError{Op: op, Err: err}
		}
	}
}

func (c *Client) attempt(ctx context.Context, method, target string, raw []byte, hasBody, gzipped bool, signed map[string]string) (int, http.Header, []byte, error) {
	ctx, cancel := context.WithTimeout(ctx, c.cfg.timeout)
	defer cancel()
	var reader io.Reader
	if method == http.MethodPost {
		reader = bytes.NewReader(raw)
	}
	req, err := http.NewRequestWithContext(ctx, method, target, reader)
	if err != nil {
		return 0, nil, nil, err
	}
	req.Host = c.host
	for name, value := range signed {
		req.Header.Set(name, value)
	}
	req.Header.Set("Accept", "application/json")
	// Set explicitly, so that the transport hands the gzipped bytes over and they are read here.
	req.Header.Set("Accept-Encoding", "gzip")
	req.Header.Set("User-Agent", userAgent)
	if hasBody {
		req.Header.Set("Content-Type", "application/json")
	}
	if gzipped {
		req.Header.Set("Content-Encoding", "gzip")
	}
	res, err := c.http.Do(req)
	if err != nil {
		return 0, nil, nil, err
	}
	data, err := readAnswer(res)
	if err != nil {
		if res.StatusCode >= 400 {
			return res.StatusCode, res.Header, nil, nil // the status is enough for a refusal
		}
		return 0, nil, nil, err
	}
	return res.StatusCode, res.Header, data, nil
}

func refusalFrom(status int, data []byte) Refusal {
	var answer struct {
		Reason  *string `json:"reason"`
		Field   *string `json:"field"`
		Message *string `json:"message"`
	}
	_ = json.Unmarshal(data, &answer) // a body that is not JSON keeps the defaults
	r := Refusal{Status: status, Reason: "http_" + strconv.Itoa(status), Message: http.StatusText(status)}
	if answer.Reason != nil {
		r.Reason = *answer.Reason
	}
	if answer.Field != nil {
		r.Field = *answer.Field
	}
	if answer.Message != nil {
		r.Message = *answer.Message
	}
	return r
}
