package safeskynetwork

import (
	"context"
	"errors"
	"sort"
	"time"
)

const maxDatagram = 65535

// sendUDP sends one position over UDP and collects the replies, under the supervision of the link (specification
// 4.8). One send at a time on the flow. At most one position of an aircraft waits: a newer one for the same
// aircraft replaces it (the older returns Skipped), so positions never pile up behind a slow link.
func (c *Client) sendUDP(ctx context.Context, p Position) (*SendResult, error) {
	var datagram []byte
	if c.cfg.udpLayout == Binary {
		var err error
		if datagram, err = binaryDatagram(c.key, p); err != nil {
			return nil, err
		}
	} else {
		datagram = textDatagram(c.key, p)
	}

	c.waitMu.Lock()
	c.tickets++
	ticket := c.tickets
	c.waiting[p.ID] = ticket
	c.waitMu.Unlock()

	c.udpMu.Lock()
	defer c.udpMu.Unlock()

	c.waitMu.Lock()
	mine := c.waiting[p.ID] == ticket
	if mine {
		delete(c.waiting, p.ID)
	}
	c.waitMu.Unlock()
	if !mine {
		c.mu.Lock()
		last := c.last[p.ID]
		c.mu.Unlock()
		return &SendResult{Traffic: orEmpty(last.traffic), Advisories: orEmpty(last.advisories), Transport: UDP,
			Skipped: true, Link: c.linkStatus()}, nil
	}
	if ctx.Err() != nil {
		return nil, &TransportError{Op: c.udpOp(), Err: ctx.Err()}
	}

	c.link.noteSend(c.clock())
	// A rebind the backoff now allows, or one a platform signal asked for, happens before the send.
	if c.link.rebindDue(c.clock()) && !c.rebind(ctx) {
		return c.unanswered(ctx, true), nil
	}
	transport := c.openIfNeeded(ctx)
	if transport == nil {
		return c.unanswered(ctx, true), nil
	}
	transport.drain()
	if err := transport.send(datagram); err != nil {
		switch classifyUDP(err) {
		case failureOffline:
			c.warnf("%s: %v", c.udpOp(), err)
			return c.unanswered(ctx, true), nil
		case failureDeadSocket:
			// The socket itself is gone (the system closed it): a fresh one at once, outside the backoff. This
			// send counts as unanswered; the next one goes out on the new socket.
			c.warnf("%s: %v", c.udpOp(), err)
			c.replaceTransport(ctx)
			return c.unanswered(ctx, false), nil
		default:
			return nil, &TransportError{Op: c.udpOp(), Err: err}
		}
	}

	replies := map[int]*reply{}
	total := -1
	deadline := c.clock() + c.cfg.udpReplyTimeout
	for total < 0 || len(replies) < total {
		remaining := deadline - c.clock()
		if remaining <= 0 {
			break
		}
		data, err := transport.receive(ctx, remaining)
		if err != nil {
			if ctx.Err() != nil {
				return nil, &TransportError{Op: c.udpOp(), Err: ctx.Err()}
			}
			if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) {
				// The transport saw the caller's deadline pass before ctx.Err() reported it.
				return nil, &TransportError{Op: c.udpOp(), Err: err}
			}
			break // for example an ICMP error: no reply
		}
		if data == nil {
			if ctx.Err() != nil {
				return nil, &TransportError{Op: c.udpOp(), Err: ctx.Err()}
			}
			break
		}
		r, err := decodeReply(data)
		if err != nil {
			continue // not a reply
		}
		if r.refusal != nil {
			// A refusal is a reply: the link works. A revoked key is told apart for the app.
			c.changed(c.link.noteReply(c.clock(), r.refusal.Reason == "key_revoked"))
			return nil, &RefusedError{Refusal: *r.refusal}
		}
		replies[r.index] = r
		total = r.total
	}
	if len(replies) == 0 {
		return c.unanswered(ctx, true), nil
	}
	c.changed(c.link.noteReply(c.clock(), false))
	indexes := make([]int, 0, len(replies))
	for i := range replies {
		indexes = append(indexes, i)
	}
	sort.Ints(indexes)
	items := []TrafficItem{}
	for _, i := range indexes {
		items = append(items, replies[i].items...)
	}
	// The datagrams carry an advisory among the aircraft, told apart by its type: the app sees one shape.
	traffic, advisories := splitAdvisories(items, nil)
	accepted := true
	return &SendResult{Accepted: &accepted, Traffic: traffic, Advisories: advisories, Transport: UDP,
		Link: c.linkStatus()}, nil
}

// unanswered is the outcome of a send that got no reply: counted, never an error. When this unanswered send is
// the one that makes the link lost (or the backoff has elapsed meanwhile), the socket is rebound right away, so
// the next position goes out on a fresh one without waiting for another send. Called under udpMu.
func (c *Client) unanswered(ctx context.Context, recover bool) *SendResult {
	c.changed(c.link.noteUnanswered(c.clock()))
	if recover && c.link.rebindDue(c.clock()) {
		c.rebind(ctx)
	}
	return &SendResult{Traffic: []TrafficItem{}, Advisories: []TrafficItem{}, Transport: UDP, Link: c.linkStatus()}
}

// rebind is a rebind decided by the supervisor: counted for the backoff, then the flow is replaced.
func (c *Client) rebind(ctx context.Context) bool {
	c.link.noteRebind(c.clock(), c.jitter(c.cfg.link.RebindJitter))
	return c.replaceTransport(ctx)
}

// replaceTransport closes the flow (exactly once) and opens a new one: the host is resolved again, the local port
// is new.
func (c *Client) replaceTransport(ctx context.Context) bool {
	if c.udp != nil {
		c.udp.close()
		c.udp = nil
	}
	return c.openIfNeeded(ctx) != nil
}

// openIfNeeded returns the current flow, or a new one when there is none. An open that fails or overruns the
// rebind limit leaves no flow: the send counts as unanswered and the next attempt follows the backoff.
func (c *Client) openIfNeeded(ctx context.Context) udpTransport {
	if c.udp != nil {
		return c.udp
	}
	fresh := c.transportFactory(c.udpHost, c.udpPort)
	limited, cancel := context.WithTimeout(ctx, c.cfg.link.RebindTimeout)
	defer cancel()
	if err := fresh.open(limited); err != nil {
		fresh.close() // a socket that opened after the limit is closed, never leaked
		if ctx.Err() == nil && errors.Is(err, context.DeadlineExceeded) {
			c.warnf("%s: no network path to the API after %s", c.udpOp(), c.cfg.link.RebindTimeout)
		} else {
			c.warnf("%s: %v", c.udpOp(), err)
		}
		return nil
	}
	c.udp = fresh
	return fresh
}

func (c *Client) linkStatus() *LinkStatus {
	s := c.link.status(c.clock())
	return &s
}

// LinkStatus is the UDP link as the client sees it from the replies of the API (specification 4.8).
func (c *Client) LinkStatus() LinkStatus { return c.link.status(c.clock()) }

// SetLinkObserver registers what the app wants to hear: every change of LinkState, and the rate limited offline
// warnings. It replaces the previous observer.
func (c *Client) SetLinkObserver(observer LinkObserver) {
	c.mu.Lock()
	c.observer = observer
	c.mu.Unlock()
}

// NotifyNetworkChanged tells the client that the network changed (a new interface, a new address): the next send
// rebinds the socket first, whatever the backoff. Ignored during the startup grace.
//
// network optionally identifies the network your platform reported (its handle, its name or its transport, for
// example "100:cellular"): the same network reported again is then ignored, so a platform that repeats its signal
// never rebinds a working socket. Without it (or with an empty string) every call counts. Only the first value is
// read.
func (c *Client) NotifyNetworkChanged(network ...string) {
	id := ""
	if len(network) > 0 {
		id = network[0]
	}
	c.link.noteNetworkChanged(c.clock(), id)
}

// useTestHooks injects the clock, the transport and the jitter for the shared link scenarios. Tests only.
func (c *Client) useTestHooks(clock func() time.Duration, factory func(host string, port int) udpTransport,
	jitter func(time.Duration) time.Duration) {
	c.clock, c.transportFactory, c.jitter = clock, factory, jitter
}
