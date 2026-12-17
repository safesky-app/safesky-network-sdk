package safeskynetwork

// Link supervision (API specification 4.8): keeps the UDP link alive in flight.
//
// The only proof the link works is a reply from the server. Five seconds without a reply (since the last reply or,
// before any reply, since the first send), noticed at an unanswered send, make the link lost and rebind the socket
// (close, resolve the host again, bind on a new local port). Rebinds are spaced by a backoff with jitter, reset by
// the first reply or by a platform signal. A dead socket rebinds at once. Offline errors are quiet and
// counted. The app reads the state instead of handling a stream of errors.
//
// linkSupervisor is the pure state machine, over an injectable monotonic clock, so the shared scenarios of
// sdk/README.md run deterministically. The client owns one and drives it at every send.

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// LinkState is the state of the UDP link, as the client sees it from the replies of the API.
type LinkState string

// The states of the link.
const (
	// Connecting: no reply yet since the client started.
	Connecting LinkState = "connecting"
	// Connected: the last send was answered.
	Connected LinkState = "connected"
	// Degraded: sends went unanswered, with under five seconds of silence since the last reply.
	Degraded LinkState = "degraded"
	// Lost: a send went unanswered after five seconds without a reply; the client rebinds the socket with a backoff.
	Lost LinkState = "lost"
	// KeyRevoked: the API answered that the key is revoked or suspended. The link works, the key does not.
	KeyRevoked LinkState = "key_revoked"
)

// LinkStatus is the link as the client sees it: the state and the counters behind it.
type LinkStatus struct {
	State LinkState
	// UnansweredSends is the number of consecutive sends without a reply.
	UnansweredSends int
	// Rebinds is the number of rebinds of the socket since the last reply.
	Rebinds int
	// SinceLastReply is the time since the last reply, nil before the first one.
	SinceLastReply *time.Duration
}

// LinkSupervision holds the parameters of link supervision. The defaults (DefaultLinkSupervision) are those of
// the specification, identical in every library; change them only with a reason.
type LinkSupervision struct {
	// SilenceBeforeRebind is the time without a reply (since the last reply or, before any reply, since the first
	// send) after which an unanswered send makes the link lost and rebinds the socket.
	SilenceBeforeRebind time.Duration
	// MinRebindInterval is the time between the first rebind and the next one; it doubles up to MaxRebindInterval.
	MinRebindInterval time.Duration
	// MaxRebindInterval caps the time between two rebinds.
	MaxRebindInterval time.Duration
	// RebindJitter is a random time added to each interval, so that many devices do not rebind together.
	RebindJitter time.Duration
	// RebindTimeout is how long a rebind (resolving the host and binding) may take before it counts as failed.
	RebindTimeout time.Duration
	// StartupGrace is the time after the first send during which NotifyNetworkChanged is ignored.
	StartupGrace time.Duration
	// OfflineWarningInterval is the time between two offline warnings.
	OfflineWarningInterval time.Duration
}

// DefaultLinkSupervision returns the values of the specification.
func DefaultLinkSupervision() LinkSupervision {
	return LinkSupervision{
		SilenceBeforeRebind: 5 * time.Second, MinRebindInterval: 5 * time.Second, MaxRebindInterval: 30 * time.Second,
		RebindJitter: time.Second, RebindTimeout: 10 * time.Second, StartupGrace: 3 * time.Second,
		OfflineWarningInterval: 30 * time.Second,
	}
}

func (l LinkSupervision) validate() error {
	for name, d := range map[string]time.Duration{
		"SilenceBeforeRebind": l.SilenceBeforeRebind, "MinRebindInterval": l.MinRebindInterval,
		"MaxRebindInterval": l.MaxRebindInterval, "RebindJitter": l.RebindJitter,
		"RebindTimeout": l.RebindTimeout, "StartupGrace": l.StartupGrace, "OfflineWarningInterval": l.OfflineWarningInterval,
	} {
		if d < 0 {
			return &ValidationError{Field: "link_supervision", Message: name + ": 0 or more"}
		}
	}
	if l.MaxRebindInterval < l.MinRebindInterval {
		return &ValidationError{Field: "link_supervision", Message: "MaxRebindInterval: at least MinRebindInterval"}
	}
	return nil
}

// WithLinkSupervision sets the parameters of link supervision (specification 4.8).
func WithLinkSupervision(l LinkSupervision) Option { return func(c *config) { c.link = l } }

// LinkObserver is what the app wants to hear from the link: every state change, and the rate limited offline
// warnings. Both are called on the goroutine that sends. Either function may be nil.
type LinkObserver struct {
	StateChanged func(LinkState)
	Warning      func(message string)
}

// failureKind is one of the three classes of the specification for a UDP transport failure.
type failureKind int

const (
	// failureOffline: no network can carry the datagram now. Quiet, counts as unanswered.
	failureOffline failureKind = iota
	// failureDeadSocket: the socket itself is gone (the system closed it). Rebind at once.
	failureDeadSocket
	// failureOther: anything else. Raised to the caller.
	failureOther
)

var offlineText = []string{
	"network is unreachable", "network is down", "no route to host", "host is down", "assign requested address",
	"connection refused", "connection reset", "operation not permitted", "timed out", "resource temporarily unavailable",
	"no such host", "server misbehaving", "temporary failure in name resolution",
}

var deadText = []string{"bad file descriptor", "use of closed network connection", "socket is not connected",
	"broken pipe", "not a socket"}

// classifyUDP sorts a transport error into the three classes of the specification: the errno first, the text of
// the message when there is none.
func classifyUDP(err error) failureKind {
	if errors.Is(err, os.ErrDeadlineExceeded) || errors.Is(err, context.DeadlineExceeded) {
		return failureOffline
	}
	var dns *net.DNSError
	if errors.As(err, &dns) {
		return failureOffline
	}
	if errors.Is(err, net.ErrClosed) {
		return failureDeadSocket
	}
	var errno syscall.Errno
	if errors.As(err, &errno) {
		switch errno {
		case syscall.ENETUNREACH, syscall.ENETDOWN, syscall.EHOSTUNREACH, syscall.EHOSTDOWN, syscall.EADDRNOTAVAIL,
			syscall.ECONNREFUSED, syscall.ECONNRESET, syscall.EPERM, syscall.ETIMEDOUT, syscall.EAGAIN:
			return failureOffline
		case syscall.EBADF, syscall.ENOTCONN, syscall.EPIPE, syscall.ECANCELED, syscall.ENOTSOCK:
			return failureDeadSocket
		}
	}
	lower := strings.ToLower(err.Error())
	for _, t := range offlineText {
		if strings.Contains(lower, t) {
			return failureOffline
		}
	}
	for _, t := range deadText {
		if strings.Contains(lower, t) {
			return failureDeadSocket
		}
	}
	return failureOther
}

// udpTransport is one UDP flow to the API. datagramTransport is the real one; tests inject a fake.
type udpTransport interface {
	// open resolves the host and binds a socket on a new local port, within the context's deadline.
	open(ctx context.Context) error
	// send sends one datagram.
	send(datagram []byte) error
	// receive returns the next datagram received, or nil when none came within timeout. A cancelled context
	// returns its error.
	receive(ctx context.Context, timeout time.Duration) ([]byte, error)
	// drain drops late replies to an earlier datagram.
	drain()
	close()
}

// datagramTransport is the real transport: a UDP socket on an ephemeral port, the host resolved at open.
type datagramTransport struct {
	host   string
	port   int
	conn   *net.UDPConn
	target *net.UDPAddr
	buf    []byte
}

func newDatagramTransport(host string, port int) udpTransport {
	return &datagramTransport{host: host, port: port, buf: make([]byte, maxDatagram)}
}

func (t *datagramTransport) open(ctx context.Context) error {
	// Resolved at every open: a rebind after a network change never reuses a stale address.
	ip := net.ParseIP(strings.Trim(t.host, "[]"))
	if ip == nil {
		addresses, err := net.DefaultResolver.LookupIPAddr(ctx, t.host)
		if err != nil {
			return err
		}
		if len(addresses) == 0 {
			return &net.DNSError{Err: "no address", Name: t.host}
		}
		ip = addresses[0].IP
	}
	network := "udp6"
	if ip.To4() != nil {
		network = "udp4"
	}
	// Not connected: the replies are read on the socket the datagram left from, whatever address they come from.
	conn, err := net.ListenUDP(network, nil)
	if err != nil {
		return err
	}
	t.conn, t.target = conn, &net.UDPAddr{IP: ip, Port: t.port}
	return nil
}

func (t *datagramTransport) send(datagram []byte) error {
	if t.conn == nil {
		return net.ErrClosed
	}
	_, err := t.conn.WriteToUDP(datagram, t.target)
	return err
}

func (t *datagramTransport) receive(ctx context.Context, timeout time.Duration) ([]byte, error) {
	conn := t.conn
	if conn == nil {
		return nil, net.ErrClosed
	}
	deadline := time.Now().Add(timeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	// A cancelled context stops the wait at once. The function may still run after this call returned (stop
	// cannot hold back one already started), when Close may have closed the socket and cleared t.conn: it
	// works on the socket of this wait, never on t.conn, and a deadline on a closed socket is harmless.
	stop := context.AfterFunc(ctx, func() { _ = conn.SetReadDeadline(time.Now()) })
	defer stop()
	if err := conn.SetReadDeadline(deadline); err != nil {
		return nil, err
	}
	n, _, err := conn.ReadFromUDP(t.buf)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if errors.Is(err, os.ErrDeadlineExceeded) {
			// The read deadline and the context's own deadline can fire in the same instant; when the read wins,
			// ctx.Err() is still nil for a moment. A context deadline that has passed is the caller's deadline.
			if d, ok := ctx.Deadline(); ok && !time.Now().Before(d) {
				return nil, context.DeadlineExceeded
			}
			return nil, nil
		}
		return nil, err
	}
	return append([]byte(nil), t.buf[:n]...), nil
}

func (t *datagramTransport) drain() {
	if t.conn == nil {
		return
	}
	for {
		// A deadline in the past would fail before reading, so a very short one in the future reads what is
		// already queued.
		if t.conn.SetReadDeadline(time.Now().Add(time.Millisecond)) != nil {
			return
		}
		if _, _, err := t.conn.ReadFromUDP(t.buf); err != nil {
			return
		}
	}
}

func (t *datagramTransport) close() {
	if t.conn != nil {
		_ = t.conn.Close()
		t.conn = nil
	}
}

// linkSupervisor is the state machine of link supervision. Times are a monotonic clock as elapsed durations.
// Safe for concurrent use.
type linkSupervisor struct {
	options LinkSupervision

	mu              sync.Mutex
	state           LinkState
	unanswered      int
	rebinds         int
	lastReplyAt     *time.Duration
	nextRebindAt    *time.Duration
	firstSendAt     *time.Duration
	rebindRequested bool
	lastNetwork     string
	lastWarningAt   *time.Duration
}

func newLinkSupervisor(options LinkSupervision) *linkSupervisor {
	return &linkSupervisor{options: options, state: Connecting}
}

// noteSend marks a send about to go; the startup grace counts from the first one.
func (l *linkSupervisor) noteSend(now time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.firstSendAt == nil {
		l.firstSendAt = &now
	}
}

// rebindDue says whether the socket must be rebound now: a platform signal asked for it, or the link is lost (the
// silence reached SilenceBeforeRebind at an unanswered send) and the backoff allows another attempt.
func (l *linkSupervisor) rebindDue(now time.Duration) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.rebindRequested {
		return true
	}
	if l.state != Lost {
		return false
	}
	return l.nextRebindAt == nil || now >= *l.nextRebindAt
}

// noteRebind records a rebind attempt (successful or not) and schedules the earliest next one: 5, 10, 20, 30 s
// and so on, plus the jitter.
func (l *linkSupervisor) noteRebind(now time.Duration, jitter time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.rebindRequested = false
	l.rebinds++
	seconds := math.Min(l.options.MinRebindInterval.Seconds()*math.Pow(2, float64(l.rebinds-1)),
		l.options.MaxRebindInterval.Seconds())
	wait := time.Duration(seconds*float64(time.Second)) + jitter
	if wait < 0 {
		wait = 0
	}
	next := now + wait
	l.nextRebindAt = &next
}

// noteReply records a reply: the link works. It returns the new state, or "" when it did not change.
func (l *linkSupervisor) noteReply(now time.Duration, keyRevoked bool) LinkState {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.unanswered, l.rebinds = 0, 0
	l.nextRebindAt = nil
	l.rebindRequested = false
	l.lastReplyAt = &now
	if keyRevoked {
		return l.transition(KeyRevoked)
	}
	return l.transition(Connected)
}

// noteUnanswered records a send that got no reply (or could not leave). The silence is the time since the last
// reply or, before any reply, since the first send: at SilenceBeforeRebind or more the link is lost. The counter
// of unanswered sends goes on for the app; it no longer decides. It returns the new state, or "".
func (l *linkSupervisor) noteUnanswered(now time.Duration) LinkState {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.unanswered++
	since := l.lastReplyAt
	if since == nil {
		since = l.firstSendAt
	}
	if since != nil && now-*since >= l.options.SilenceBeforeRebind {
		return l.transition(Lost)
	}
	// Before the first reply the client is still connecting, not degraded.
	if l.lastReplyAt == nil && l.state == Connecting {
		return ""
	}
	return l.transition(Degraded)
}

// noteNetworkChanged records a platform signal. Ignored during the startup grace and before the first send, and
// when network names the network of the previous signal (the same network reported again). An empty network
// carries no identity: every such call counts. Returns whether it was taken into account.
func (l *linkSupervisor) noteNetworkChanged(now time.Duration, network string) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if network != "" {
		// The identity is recorded even during the grace: the same network reported later is still a repeat.
		if network == l.lastNetwork {
			return false
		}
		l.lastNetwork = network
	}
	if l.firstSendAt == nil || now-*l.firstSendAt < l.options.StartupGrace {
		return false
	}
	l.rebinds = 0
	l.nextRebindAt = nil
	l.rebindRequested = true
	return true
}

// shouldWarn says whether an offline warning may be emitted now (one per OfflineWarningInterval).
func (l *linkSupervisor) shouldWarn(now time.Duration) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.lastWarningAt != nil && now-*l.lastWarningAt < l.options.OfflineWarningInterval {
		return false
	}
	l.lastWarningAt = &now
	return true
}

func (l *linkSupervisor) status(now time.Duration) LinkStatus {
	l.mu.Lock()
	defer l.mu.Unlock()
	s := LinkStatus{State: l.state, UnansweredSends: l.unanswered, Rebinds: l.rebinds}
	if l.lastReplyAt != nil {
		since := now - *l.lastReplyAt
		s.SinceLastReply = &since
	}
	return s
}

func (l *linkSupervisor) transition(next LinkState) LinkState {
	if next == l.state {
		return ""
	}
	l.state = next
	return next
}

// udpOp names the UDP socket in errors and warnings.
func (c *Client) udpOp() string { return "UDP " + net.JoinHostPort(c.udpHost, strconv.Itoa(c.udpPort)) }

func (c *Client) warnf(format string, args ...any) {
	if !c.link.shouldWarn(c.clock()) {
		return
	}
	c.mu.Lock()
	observer := c.observer
	c.mu.Unlock()
	if observer.Warning != nil {
		observer.Warning(fmt.Sprintf(format, args...))
	}
}

func (c *Client) changed(state LinkState) {
	if state == "" {
		return
	}
	c.mu.Lock()
	observer := c.observer
	c.mu.Unlock()
	if observer.StateChanged != nil {
		observer.StateChanged(state)
	}
}
