// Command live_check runs the library once against the SafeSky Network API sandbox: health, a position over
// each transport and layout, a batch, the traffic around a point and in a box, and two refusals. It prints one
// line per step and exits with a non zero status on anything unexpected.
//
//	go run ./examples/live_check ssn_test_...
//	SAFESKY_NETWORK_KEY=ssn_test_... go run ./examples/live_check
package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	safeskynetwork "safesky-network.com/sdk/go"
)

const (
	lang     = "go"
	callSign = "SDKTEST"
)

func pos(id string, latitude float64) safeskynetwork.Position {
	return safeskynetwork.Position{ID: id, Latitude: latitude, Longitude: 4.7005, Altitude: 450, GroundSpeed: 42,
		Course: 90, AircraftType: "MOTORPLANE", CallSign: callSign}
}

var failures int

func fail(step string, format string, args ...any) {
	failures++
	fmt.Printf("%s: UNEXPECTED %s\n", step, fmt.Sprintf(format, args...))
}

func accepted(r *safeskynetwork.SendResult) bool { return r.Accepted != nil && *r.Accepted }

// expectUnits checks that err is a refusal with the reason units.
func expectUnits(step string, err error) {
	var refused *safeskynetwork.RefusedError
	if errors.As(err, &refused) && refused.Reason == "units" {
		fmt.Printf("%s: refused as expected, %d %s %s\n", step, refused.Status, refused.Reason, refused.Field)
		return
	}
	fail(step, "want a refusal with reason units, got %v", err)
}

func main() {
	key := os.Getenv("SAFESKY_NETWORK_KEY")
	if len(os.Args) > 1 {
		key = os.Args[1]
	}
	if !strings.HasPrefix(key, "ssn_test_") {
		fmt.Fprintln(os.Stderr, "Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.")
		os.Exit(2)
	}
	ctx := context.Background()
	client, err := safeskynetwork.NewClient(key)
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(2)
	}
	defer client.Close()

	if health, err := client.Health(ctx); err != nil {
		fail("health", "%v", err)
	} else if health["ok"] != true {
		fail("health", "%v", health)
	} else {
		fmt.Println("health:", health)
	}

	if r, err := client.SendPosition(ctx, pos(lang+"-udp-bin", 50.8798)); err != nil || !accepted(r) {
		fail("udp binary", "result %+v, error %v", r, err)
	} else {
		fmt.Printf("udp binary: accepted, %d aircraft\n", len(r.Traffic))
	}

	text, err := safeskynetwork.NewClient(key, safeskynetwork.WithUDPLayout(safeskynetwork.Text))
	if err != nil {
		fail("udp text", "%v", err)
	} else {
		if r, err := text.SendPosition(ctx, pos(lang+"-udp-txt", 50.8801)); err != nil || !accepted(r) {
			fail("udp text", "result %+v, error %v", r, err)
		} else {
			fmt.Printf("udp text: accepted, %d aircraft\n", len(r.Traffic))
		}
		_ = text.Close()
	}

	if r, err := client.SendPosition(ctx, pos(lang+"-https", 50.8805), safeskynetwork.Via(safeskynetwork.HTTPS),
		safeskynetwork.WithRadius(5000)); err != nil || !accepted(r) {
		fail("https", "result %+v, error %v", r, err)
	} else {
		var signs []string
		for _, t := range r.Traffic[:min(5, len(r.Traffic))] {
			signs = append(signs, t.CallSign)
		}
		fmt.Printf("https: accepted, %d aircraft, first call signs %q\n", len(r.Traffic), signs)
	}

	fleet := make([]safeskynetwork.Position, 3)
	for i := range fleet {
		fleet[i] = pos(fmt.Sprintf("%s-fleet-%d", lang, i), 50.880+float64(i)/1000)
	}
	if b, err := client.SendPositions(ctx, fleet); err != nil || b.AcceptedCount != 3 || len(b.Refused) != 0 {
		fail("batch", "result %+v, error %v", b, err)
	} else {
		fmt.Printf("batch: %d accepted, %d refused\n", b.AcceptedCount, len(b.Refused))
	}

	time.Sleep(3 * time.Second)

	if tr, err := client.Traffic(ctx, 50.8798, 4.7005, 3000); err != nil {
		fail("traffic around", "%v", err)
	} else {
		ours := 0
		for _, t := range tr.Traffic {
			if t.CallSign == callSign {
				ours++
			}
		}
		fmt.Printf("traffic around: %d aircraft, %d with call sign %s, limits %v\n", len(tr.Traffic), ours, callSign, tr.Limits)
	}

	if box, err := client.TrafficInBox(ctx, 50.5, 4.0, 51.0, 4.9); err != nil {
		fail("box", "%v", err)
	} else {
		fmt.Printf("box: %d aircraft\n", len(box.Traffic))
	}

	high := pos(lang+"-refused-https", 50.8798)
	high.Altitude = 99999
	_, err = client.SendPosition(ctx, high, safeskynetwork.Via(safeskynetwork.HTTPS))
	expectUnits("refusal over https", err)

	high = pos(lang+"-refused-udp", 50.8798)
	high.Altitude = 20000
	_, err = client.SendPosition(ctx, high)
	expectUnits("refusal over udp", err)

	if failures > 0 {
		fmt.Printf("%d unexpected results\n", failures)
		os.Exit(1)
	}
	fmt.Println("all as expected")
}
