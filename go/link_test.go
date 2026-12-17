package safeskynetwork

// The shared link scenarios of sdk/README.md (S1 to S15), against a fake transport and a fake clock: no test
// sleeps for the backoff, none needs the network. API specification 4.8. S10 does not apply: a datagram send in
// Go never blocks. The fake sends are instantaneous, so the scenarios advance the clock 2 s before each unanswered
// send: the 1st and 2nd are degraded (2 s, 4 s of silence) and the 3rd is lost (6 s, at or over the 5 s of
// SilenceBeforeRebind).

import (
	"context"
	"errors"
	"net"
	"os"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"
)

// behaviour is what the fake transport does with the next send.
type behaviour struct {
	kind    string
	refusal *Refusal
	hold    time.Duration
}

// fakeLink makes the transports, scripts them, counts the opens and gives a new local port each time. The last
// behaviour repeats.
type fakeLink struct {
	mu         sync.Mutex
	script     []behaviour
	transports []*fakeTransport
	sent       int
	openFails  bool
	openHangs  time.Duration
}

func newFakeLink() *fakeLink { return &fakeLink{script: []behaviour{{kind: "reply"}}} }

func (f *fakeLink) set(b ...behaviour) {
	f.mu.Lock()
	f.script = append([]behaviour(nil), b...)
	f.mu.Unlock()
}

func (f *fakeLink) next() behaviour {
	f.mu.Lock()
	defer f.mu.Unlock()
	if len(f.script) > 1 {
		b := f.script[0]
		f.script = f.script[1:]
		return b
	}
	return f.script[0]
}

func (f *fakeLink) opens() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.transports)
}

func (f *fakeLink) sentCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.sent
}

func (f *fakeLink) transport(i int) *fakeTransport {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.transports[i]
}

func (f *fakeLink) make(host string, port int) udpTransport {
	f.mu.Lock()
	defer f.mu.Unlock()
	t := &fakeTransport{link: f, port: 40000 + len(f.transports) + 1}
	f.transports = append(f.transports, t)
	return t
}

type fakeTransport struct {
	link    *fakeLink
	port    int
	mu      sync.Mutex
	mailbox [][]byte
	closes  int
}

func (t *fakeTransport) open(ctx context.Context) error {
	t.link.mu.Lock()
	fails, hangs := t.link.openFails, t.link.openHangs
	t.link.mu.Unlock()
	if fails {
		return &net.OpError{Op: "dial", Err: syscall.ENETUNREACH}
	}
	if hangs > 0 {
		select {
		case <-time.After(hangs):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}

func (t *fakeTransport) send(datagram []byte) error {
	t.link.mu.Lock()
	t.link.sent++
	t.link.mu.Unlock()
	b := t.link.next()
	switch b.kind {
	case "reply":
		t.mu.Lock()
		t.mailbox = append(t.mailbox, encodeBinaryReply(1, 1, []TrafficItem{other}))
		t.mu.Unlock()
	case "silent":
	case "refuse":
		t.mu.Lock()
		t.mailbox = append(t.mailbox, encodeBinaryRefusal(*b.refusal))
		t.mu.Unlock()
	case "offline":
		return &net.OpError{Op: "write", Err: os.NewSyscallError("sendto", syscall.ENETUNREACH)}
	case "dead":
		return &net.OpError{Op: "write", Err: syscall.EBADF}
	case "other":
		return &net.OpError{Op: "write", Err: syscall.EACCES}
	case "hold":
		time.Sleep(b.hold)
		return &net.OpError{Op: "write", Err: syscall.ENETUNREACH}
	}
	return nil
}

func (t *fakeTransport) receive(ctx context.Context, timeout time.Duration) ([]byte, error) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if len(t.mailbox) == 0 {
		return nil, nil
	}
	data := t.mailbox[0]
	t.mailbox = t.mailbox[1:]
	return data, nil
}

func (t *fakeTransport) drain() {
	t.mu.Lock()
	t.mailbox = nil
	t.mu.Unlock()
}

func (t *fakeTransport) close() {
	t.mu.Lock()
	t.closes++
	t.mu.Unlock()
}

func (t *fakeTransport) closed() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.closes
}

type fakeClock struct {
	mu  sync.Mutex
	now time.Duration
}

func (c *fakeClock) read() time.Duration {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) advance(seconds float64) {
	c.mu.Lock()
	c.now += time.Duration(seconds * float64(time.Second))
	c.mu.Unlock()
}

type scene struct {
	t        *testing.T
	link     *fakeLink
	clock    *fakeClock
	client   *Client
	mu       sync.Mutex
	states   []LinkState
	warnings []string
	tick     int64
}

func newScene(t *testing.T) *scene {
	s := &scene{t: t, link: newFakeLink(), clock: &fakeClock{now: 24 * time.Hour}}
	l := DefaultLinkSupervision()
	l.RebindTimeout = 50 * time.Millisecond
	client, err := NewClient(testKey, WithUDPAddress("udp.test", 52100), WithMinInterval(0), WithLinkSupervision(l))
	if err != nil {
		t.Fatal(err)
	}
	client.useTestHooks(s.clock.read, s.link.make, func(time.Duration) time.Duration { return 500 * time.Millisecond })
	client.SetLinkObserver(LinkObserver{
		StateChanged: func(st LinkState) { s.mu.Lock(); s.states = append(s.states, st); s.mu.Unlock() },
		Warning:      func(m string) { s.mu.Lock(); s.warnings = append(s.warnings, m); s.mu.Unlock() },
	})
	t.Cleanup(func() { _ = client.Close() })
	s.client = client
	return s
}

// fix is a position of the same aircraft with a fix one second newer than the previous one.
func (s *scene) fix() Position {
	s.mu.Lock()
	s.tick++
	tick := s.tick
	s.mu.Unlock()
	p := position("link-1")
	p.LastUpdate = 1_763_200_000 + tick
	return p
}

func (s *scene) send() *SendResult {
	s.t.Helper()
	r, err := s.client.SendPosition(ctx, s.fix())
	if err != nil {
		s.t.Fatalf("send: %v", err)
	}
	return r
}

// sendUnanswered sends n positions that will go unanswered, the clock advanced 2 s before each one: three of them
// cross the 5 s of silence at the third.
func (s *scene) sendUnanswered(n int) {
	for i := 0; i < n; i++ {
		s.clock.advance(2)
		s.send()
	}
}

func (s *scene) statesSeen() []LinkState {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]LinkState(nil), s.states...)
}

func (s *scene) warningCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.warnings)
}

// connect is a first reply: the link is connected on its first socket.
func (s *scene) connect() {
	s.t.Helper()
	first := s.send()
	if first.Accepted == nil || !*first.Accepted || first.Link.State != Connected || s.link.opens() != 1 {
		s.t.Fatalf("connect: %+v, opens %d", first, s.link.opens())
	}
}

func (s *scene) wantOpens(n int, why string) {
	s.t.Helper()
	if got := s.link.opens(); got != n {
		s.t.Errorf("%s: %d opens, want %d", why, got, n)
	}
}

func equalStates(a, b []LinkState) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func TestLink_s1_quiet_link(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.clock.advance(2)
	r1 := s.send()
	if r1.Accepted != nil || r1.Link.State != Degraded || r1.Link.UnansweredSends != 1 {
		t.Errorf("first unanswered (2 s of silence): %+v", r1.Link)
	}
	s.wantOpens(1, "the first unanswered send does not rebind")
	s.clock.advance(2)
	r2 := s.send()
	if r2.Link.State != Degraded {
		t.Errorf("second unanswered (4 s of silence): %+v", r2.Link)
	}
	s.wantOpens(1, "the second unanswered send does not rebind")
	s.clock.advance(2)
	r3 := s.send()
	if r3.Link.State != Lost || r3.Link.UnansweredSends != 3 || r3.Link.Rebinds != 1 {
		t.Errorf("third unanswered (6 s of silence): %+v", r3.Link)
	}
	s.wantOpens(2, "the third unanswered send rebinds: a new transport, the host resolved again")
	if s.link.transport(0).port == s.link.transport(1).port {
		t.Error("the local port must be new")
	}
	if s.link.transport(0).closed() != 1 {
		t.Error("the old socket is closed once")
	}
}

func TestLink_s2_backoff(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.wantOpens(2, "after three unanswered")
	// The next rebinds happen no sooner than 5, 10, 20, 30, 30 s after the previous one, plus the jitter (0.5 s
	// here). Sends in between go on through the current socket.
	for i, interval := range []float64{5, 10, 20, 30, 30} {
		expected := i + 3
		before := s.link.sentCount()
		s.clock.advance(interval + 0.4)
		s.send()
		s.wantOpens(expected-1, "no rebind before the interval")
		if s.link.sentCount() != before+1 {
			t.Error("the send went on through the current socket")
		}
		s.clock.advance(0.1)
		s.send()
		s.wantOpens(expected, "a rebind once the interval elapsed")
	}
}

func TestLink_s3_reply_resets(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.clock.advance(5.5)
	s.send()
	s.wantOpens(3, "a rebind after the backoff")
	s.link.set(behaviour{kind: "reply"})
	back := s.send()
	if back.Link.State != Connected || back.Link.UnansweredSends != 0 || back.Link.Rebinds != 0 ||
		back.Link.SinceLastReply == nil || *back.Link.SinceLastReply != 0 {
		t.Errorf("after a reply: %+v", back.Link)
	}
	// The next outage starts again at the first interval.
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.wantOpens(4, "a rebind at the third unanswered")
	s.clock.advance(5.4)
	s.send()
	s.wantOpens(4, "no rebind before 5.5 s")
	s.clock.advance(0.1)
	s.send()
	s.wantOpens(5, "a rebind at 5.5 s")
}

func TestLink_s4_refusal_is_life(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"}, behaviour{kind: "silent"},
		behaviour{kind: "refuse", refusal: &Refusal{Status: 422, Reason: "units", Field: "altitude", Message: "m"}})
	s.sendUnanswered(2)
	_, err := s.client.SendPosition(ctx, s.fix())
	var refused *RefusedError
	if !errors.As(err, &refused) || refused.Reason != "units" {
		t.Fatalf("want a refusal, got %v", err)
	}
	status := s.client.LinkStatus()
	if status.State != Connected || status.UnansweredSends != 0 {
		t.Errorf("after a refusal: %+v", status)
	}
	s.wantOpens(1, "a refusal is a reply: no rebind")
}

func TestLink_s5_platform_signal(t *testing.T) {
	s := newScene(t)
	s.connect()
	// Within the startup grace the signal changes nothing.
	s.clock.advance(2.9)
	s.client.NotifyNetworkChanged()
	s.send()
	s.wantOpens(1, "a signal within the grace")
	// After the grace, during a backoff, it brings the rebind forward and restarts the backoff at 5 s.
	s.clock.advance(0.1)
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.wantOpens(2, "three unanswered")
	s.clock.advance(1)
	s.client.NotifyNetworkChanged()
	s.send()
	s.wantOpens(3, "the next send rebinds first")
	s.clock.advance(5.4)
	s.send()
	s.wantOpens(3, "no rebind before 5.5 s")
	s.clock.advance(0.1)
	s.send()
	s.wantOpens(4, "a rebind at 5.5 s")
}

func TestLink_s6_rebind_fails(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.link.mu.Lock()
	s.link.openFails = true
	s.link.mu.Unlock()
	s.sendUnanswered(3)
	if s.link.transport(0).closed() != 1 {
		t.Error("the old socket is closed exactly once")
	}
	s.wantOpens(2, "a failed open counts as an attempt")
	if s.link.transport(1).closed() != 1 {
		t.Error("the transport that refused to open is not left half open")
	}
	// The client stays usable: the send returns unanswered, and a rebind follows the backoff.
	s.link.mu.Lock()
	s.link.openFails = false
	s.link.openHangs = 200 * time.Millisecond
	s.link.mu.Unlock()
	s.clock.advance(5.5)
	held := s.send()
	if held.Accepted != nil || held.Link.State != Lost || held.Link.Rebinds != 2 {
		t.Errorf("held: %+v", held.Link)
	}
	if s.link.transport(2).closed() != 1 {
		t.Error("a transport that overran the limit is closed, not leaked")
	}
	s.link.mu.Lock()
	s.link.openHangs = 0
	s.link.mu.Unlock()
	s.link.set(behaviour{kind: "reply"})
	s.clock.advance(10.5)
	if back := s.send(); back.Link.State != Connected {
		t.Errorf("back: %+v", back.Link)
	}
}

func TestLink_s7_dead_socket(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "dead"}, behaviour{kind: "reply"})
	dead := s.send()
	if dead.Accepted != nil || dead.Link.State != Degraded || dead.Link.Rebinds != 0 {
		t.Errorf("dead: %+v", dead.Link)
	}
	s.wantOpens(2, "the socket is replaced at once")
	if s.link.transport(0).closed() != 1 {
		t.Error("the dead socket is closed once")
	}
	if back := s.send(); back.Link.State != Connected {
		t.Errorf("back: %+v", back.Link)
	}
	if s.link.sentCount() != 3 {
		t.Errorf("connect, the dead send, the next one: %d sends", s.link.sentCount())
	}
}

func TestLink_s8_offline_errors_are_quiet(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "offline"})
	s.sendUnanswered(5)
	status := s.client.LinkStatus()
	if status.State != Lost || status.UnansweredSends != 5 {
		t.Errorf("status: %+v", status)
	}
	if s.warningCount() != 1 {
		t.Errorf("one warning in 30 s whatever the number of sends, got %d", s.warningCount())
	}
	s.clock.advance(30)
	s.send()
	if s.warningCount() != 2 {
		t.Errorf("a second warning after 30 s, got %d", s.warningCount())
	}
}

func TestLink_s9_other_errors_surface(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "other"})
	_, err := s.client.SendPosition(ctx, s.fix())
	var transport *TransportError
	if !errors.As(err, &transport) || !strings.Contains(err.Error(), "udp.test:52100") {
		t.Fatalf("want a transport error naming the socket, got %v", err)
	}
	status := s.client.LinkStatus()
	if status.State != Connected || status.UnansweredSends != 0 {
		t.Errorf("status: %+v", status)
	}
}

func TestLink_s11_replace_never_queue(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "hold", hold: 300 * time.Millisecond}, behaviour{kind: "reply"})
	a, b, c := s.fix(), s.fix(), s.fix()
	results := make([]*SendResult, 3)
	var wg sync.WaitGroup
	run := func(i int, p Position) {
		defer wg.Done()
		r, err := s.client.SendPosition(ctx, p)
		if err != nil {
			t.Error(err)
		}
		results[i] = r
	}
	wg.Add(3)
	go run(0, a)
	time.Sleep(50 * time.Millisecond)
	go run(1, b)
	time.Sleep(50 * time.Millisecond)
	go run(2, c)
	wg.Wait()
	if results[0] == nil || results[0].Accepted != nil {
		t.Error("the held send returned unanswered")
	}
	if results[1] == nil || !results[1].Skipped {
		t.Error("the older waiting position was replaced")
	}
	if results[2] == nil || results[2].Accepted == nil {
		t.Error("the newest position went")
	}
	if s.link.sentCount() != 3 {
		t.Errorf("connect, the held send, the newest: %d sends", s.link.sentCount())
	}
}

func TestLink_s12_state_is_exposed(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.link.set(behaviour{kind: "reply"})
	if back := s.send(); back.Link.State != Connected {
		t.Errorf("back: %+v", back.Link)
	}
	if !equalStates(s.statesSeen(), []LinkState{Connected, Degraded, Lost, Connected}) {
		t.Errorf("states: %v", s.statesSeen())
	}
}

func TestLink_s13_clock_jumps_are_ignored(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.clock.advance(3600)
	if later := s.send(); later.Link.State != Connected {
		t.Errorf("later: %+v", later.Link)
	}
	s.wantOpens(1, "time alone never rebinds: only unanswered sends do")
	// The fake clock is the monotonic clock: an hour on it is an hour of real silence, which the next unanswered
	// send notices (revised with the silence threshold, 8 December 2026).
	s.link.set(behaviour{kind: "silent"})
	if first := s.send(); first.Link.State != Degraded {
		t.Errorf("first unanswered: %+v", first.Link)
	}
	s.clock.advance(3600)
	if quiet := s.send(); quiet.Link.State != Lost || quiet.Link.Rebinds != 1 {
		t.Errorf("quiet after an hour: %+v", quiet.Link)
	}
	s.wantOpens(2, "an unanswered send after an hour of silence rebinds once")
}

func TestLinkFiveSecondsOfSilenceAreLostAtTheFirstUnansweredSend(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "silent"})
	s.clock.advance(5)
	if lost := s.send(); lost.Link.State != Lost || lost.Link.UnansweredSends != 1 || lost.Link.Rebinds != 1 {
		t.Errorf("one unanswered send at 5 s of silence: %+v", lost.Link)
	}
	s.wantOpens(2, "lost at the first unanswered send, rebound inside it")
	if !equalStates(s.statesSeen(), []LinkState{Connected, Lost}) {
		t.Errorf("never degraded on the way: %v", s.statesSeen())
	}
}

func TestLink_s14_key_revoked(t *testing.T) {
	s := newScene(t)
	s.connect()
	s.link.set(behaviour{kind: "refuse", refusal: &Refusal{Status: 403, Reason: "key_revoked", Message: "This key is revoked."}})
	for i := 0; i < 2; i++ {
		_, err := s.client.SendPosition(ctx, s.fix())
		var refused *RefusedError
		if !errors.As(err, &refused) || refused.Reason != "key_revoked" || refused.Status != 403 {
			t.Fatalf("want key_revoked, got %v", err)
		}
	}
	if status := s.client.LinkStatus(); status.State != KeyRevoked {
		t.Errorf("status: %+v", status)
	}
	s.wantOpens(1, "the link works, the key does not: no rebind")
	if !equalStates(s.statesSeen(), []LinkState{Connected, KeyRevoked}) {
		t.Errorf("states: %v", s.statesSeen())
	}
	s.link.set(behaviour{kind: "reply"})
	if back := s.send(); back.Link.State != Connected {
		t.Errorf("back: %+v", back.Link)
	}
}

func TestLink_s15_repeated_platform_signal(t *testing.T) {
	s := newScene(t)
	s.connect()
	// The first report of a network is recorded, even during the grace.
	s.client.NotifyNetworkChanged("100:cellular")
	s.clock.advance(3.1)
	s.link.set(behaviour{kind: "silent"})
	s.sendUnanswered(3)
	s.wantOpens(2, "three unanswered")
	// The same network reported again, after the grace, changes nothing: the backoff holds.
	s.clock.advance(1)
	s.client.NotifyNetworkChanged("100:cellular")
	s.send()
	s.wantOpens(2, "a repeated signal for the same network does not rebind")
	// Another network does.
	s.client.NotifyNetworkChanged("101:wifi")
	s.send()
	s.wantOpens(3, "a new network rebinds at the next send")
	// Without an identity, every signal counts, as before.
	s.clock.advance(1)
	s.client.NotifyNetworkChanged()
	s.send()
	s.wantOpens(4, "a signal without an identity always counts")
}

func TestLinkBeforeTheFirstReplyTheStateStaysConnectingThenLost(t *testing.T) {
	s := newScene(t)
	s.link.set(behaviour{kind: "silent"})
	// Before any reply the silence counts from the first send, which itself has none: 2.5 s between the sends
	// makes the third one lost (5 s).
	if r1 := s.send(); r1.Link.State != Connecting {
		t.Errorf("first: %+v", r1.Link)
	}
	s.clock.advance(2.5)
	if r2 := s.send(); r2.Link.State != Connecting {
		t.Errorf("second (2.5 s of silence, still connecting): %+v", r2.Link)
	}
	s.clock.advance(2.5)
	if r3 := s.send(); r3.Link.State != Lost {
		t.Errorf("third (5 s of silence): %+v", r3.Link)
	}
	if !equalStates(s.statesSeen(), []LinkState{Lost}) {
		t.Errorf("states: %v", s.statesSeen())
	}
}

func TestLinkThePlatformErrorsAreClassified(t *testing.T) {
	cases := map[string]struct {
		err  error
		want failureKind
	}{
		"ENETUNREACH":  {&net.OpError{Op: "write", Err: os.NewSyscallError("sendto", syscall.ENETUNREACH)}, failureOffline},
		"EPERM":        {&net.OpError{Op: "write", Err: syscall.EPERM}, failureOffline},
		"dns":          {&net.DNSError{Err: "no such host", Name: "udp.test"}, failureOffline},
		"timeout":      {os.ErrDeadlineExceeded, failureOffline},
		"EBADF":        {&net.OpError{Op: "write", Err: syscall.EBADF}, failureDeadSocket},
		"closed":       {net.ErrClosed, failureDeadSocket},
		"ENOTCONN":     {syscall.ENOTCONN, failureDeadSocket},
		"EACCES":       {&net.OpError{Op: "write", Err: syscall.EACCES}, failureOther},
		"EADDRINUSE":   {&net.OpError{Op: "listen", Err: syscall.EADDRINUSE}, failureOther},
		"other text":   {errors.New("something else"), failureOther},
		"offline text": {errors.New("sendto failed: Network is unreachable"), failureOffline},
	}
	for name, c := range cases {
		if got := classifyUDP(c.err); got != c.want {
			t.Errorf("%s: got %v, want %v", name, got, c.want)
		}
	}
}

// A wait whose context ends as its read deadline does, followed at once by Close (a send timing out while the
// program shuts down): the function that stops the wait on cancellation may run after the wait returned and after
// Close cleared the socket. It must neither race with Close nor dereference a nil socket (found by the race
// detector in CI on 17 December 2026, a panic in the program before the fix).
func TestReceiveCancelledWhileClosing(t *testing.T) {
	for i := 0; i < 300; i++ {
		transport := newDatagramTransport("127.0.0.1", 9).(*datagramTransport)
		if err := transport.open(context.Background()); err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Millisecond)
		_, _ = transport.receive(ctx, time.Millisecond)
		transport.close()
		cancel()
	}
	time.Sleep(10 * time.Millisecond) // lets a late cancellation function run before the test ends
}
