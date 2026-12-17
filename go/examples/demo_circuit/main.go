// Command demo_circuit flies a demo circuit against the SafeSky Network API sandbox.
//
// A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
// the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
// descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
// turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
// take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
//
//	export SAFESKY_NETWORK_KEY=ssn_test_...
//	go run ./examples/demo_circuit
//	go run ./examples/demo_circuit --fault knots            # see the check catch a wrong unit
//
// The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
// the check, and never lets them be used for a submission, which needs flights of your own integration (API
// specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
// a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
// aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.
package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"math"
	"os"
	"strings"
	"time"

	safeskynetwork "safesky-network.com/sdk/go"
)

const (
	earthRadius   = 6371000.0
	noticeSeconds = 10.0              // the landing notice: GROUNDED positions after the landing, then nothing
	climbRate     = 3.0               // metres per second, up and down
	callSign      = "DEMO"            // marks a demo flight for the technical check: scored, never used for a submission
	turnRate      = 3 * math.Pi / 180 // a rate one turn, radians per second
)

var faults = []string{"knots", "feet", "fpm", "ellipsoid", "jump", "new-id"}

// routePoints is the route in metres in the frame of the take off: f ahead along the take off heading, l to the
// left. Scaled as a whole to the time in the air; the turns between the legs are arcs. Shared by the nine
// libraries: change it everywhere or nowhere.
var routePoints = [][2]float64{{0, 0}, {2000, 0}, {5500, -2500}, {8000, 2500}, {4500, 6000}, {1500, 1500}, {-1500, 1500}, {-1500, 0}, {0, 0}}

// destination is the point distance metres away from (lat, lng) on bearing degrees.
func destination(lat, lng, bearing, distance float64) (float64, float64) {
	d, b := distance/earthRadius, bearing*math.Pi/180
	p1, l1 := lat*math.Pi/180, lng*math.Pi/180
	p2 := math.Asin(math.Sin(p1)*math.Cos(d) + math.Cos(p1)*math.Sin(d)*math.Cos(b))
	l2 := l1 + math.Atan2(math.Sin(b)*math.Sin(d)*math.Cos(p1), math.Cos(d)-math.Sin(p1)*math.Sin(p2))
	return p2 * 180 / math.Pi, math.Mod(l2*180/math.Pi+540, 360) - 180
}

// bearing is the initial bearing from the first point to the second, degrees clockwise from true north.
func bearing(lat1, lng1, lat2, lng2 float64) float64 {
	p1, p2, dl := lat1*math.Pi/180, lat2*math.Pi/180, (lng2-lng1)*math.Pi/180
	y := math.Sin(dl) * math.Cos(p2)
	x := math.Cos(p1)*math.Sin(p2) - math.Sin(p1)*math.Cos(p2)*math.Cos(dl)
	return math.Mod(math.Atan2(y, x)*180/math.Pi+360, 360)
}

// sample is what the aircraft reports at one instant, before any fault.
type sample struct {
	latitude, longitude, altitude, groundSpeed, course, verticalRate float64
	status                                                           string
	airborne                                                         bool
	airborneSeconds                                                  float64 // since take off, when airborne
}

// segment is one piece of the route: a line from start along direction, or an arc around centre from startAngle,
// turning left (sign 1) or right (sign -1).
type segment struct {
	length           float64
	arc              bool
	start, direction [2]float64
	centre           [2]float64
	startAngle, sign float64
}

// route is the route flown at a given speed for about a given time: its length and the point (f, l) at a
// distance along it.
type route struct {
	length, radius float64
	segments       []segment
}

func makeRoute(airborneSeconds, speed float64) route {
	type leg struct {
		length float64
		u      [2]float64
	}
	legs := make([]leg, len(routePoints)-1)
	for i := range legs {
		df, dl := routePoints[i+1][0]-routePoints[i][0], routePoints[i+1][1]-routePoints[i][1]
		length := math.Hypot(df, dl)
		legs[i] = leg{length, [2]float64{df / length, dl / length}}
	}
	// The signed turn at each inner point, left positive.
	turns := make([]float64, len(legs)-1)
	for i := range turns {
		a, b := legs[i].u, legs[i+1].u
		turns[i] = math.Atan2(a[0]*b[1]-a[1]*b[0], a[0]*b[0]+a[1]*b[1])
	}
	half := func(i int) float64 {
		if i >= 0 && i < len(turns) {
			return math.Tan(math.Abs(turns[i]) / 2)
		}
		return 0
	}
	P, G, F := 0.0, 0.0, math.Inf(1)
	for i, g := range legs {
		P += g.length
		F = math.Min(F, g.length/(half(i-1)+half(i)))
	}
	for _, d := range turns {
		G += 2*math.Tan(math.Abs(d)/2) - math.Abs(d)
	}
	// Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
	// otherwise the largest radius they hold.
	want, r0 := airborneSeconds*speed, speed/turnRate
	k, R := (want+r0*G)/P, r0
	if r0 > k*F {
		k = want / (P - F*G)
		R = k * F
	}
	r := route{radius: R}
	cursor := [2]float64{0, 0}
	for i, g := range legs {
		v := [2]float64{routePoints[i+1][0] * k, routePoints[i+1][1] * k}
		a, t := g.u, R*half(i)
		t1 := [2]float64{v[0] - a[0]*t, v[1] - a[1]*t}
		r.segments = append(r.segments, segment{length: math.Hypot(t1[0]-cursor[0], t1[1]-cursor[1]), start: cursor, direction: a})
		if i == len(turns) {
			break
		}
		d, b := turns[i], legs[i+1].u
		sign := 0.0
		if d > 0 {
			sign = 1
		} else if d < 0 {
			sign = -1
		}
		c := [2]float64{t1[0] - sign*a[1]*R, t1[1] + sign*a[0]*R}
		r.segments = append(r.segments, segment{length: R * math.Abs(d), arc: true, centre: c,
			startAngle: math.Atan2(t1[1]-c[1], t1[0]-c[0]), sign: sign})
		cursor = [2]float64{v[0] + b[0]*t, v[1] + b[1]*t}
	}
	for _, g := range r.segments {
		r.length += g.length
	}
	return r
}

// at is the point (f, l) s metres along the route.
func (r route) at(s float64) (float64, float64) {
	for n, g := range r.segments {
		if s <= g.length || n == len(r.segments)-1 {
			if !g.arc {
				return g.start[0] + g.direction[0]*s, g.start[1] + g.direction[1]*s
			}
			th := g.startAngle + g.sign*s/r.radius
			return g.centre[0] + r.radius*math.Cos(th), g.centre[1] + r.radius*math.Sin(th)
		}
		s -= g.length
	}
	return 0, 0
}

// circuit is the flight as a function of the time since the first position, in seconds. It takes off from the
// airfield, flies the route and lands where it took off.
type circuit struct {
	lat, lng, elevation, heading, height, speed float64
	route                                       route
	airborne, climb, total                      float64
}

func makeCircuit(lat, lng, elevation, heading, height, speed, minutes float64) circuit {
	c := circuit{lat: lat, lng: lng, elevation: elevation, heading: heading, height: height, speed: speed}
	c.route = makeRoute(minutes*60, speed)
	c.airborne = c.route.length / speed
	c.climb = height / climbRate
	// Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
	c.total = c.airborne + noticeSeconds
	return c
}

// at is the point on the route tau seconds after take off.
func (c circuit) at(tau float64) (float64, float64) {
	f, l := c.route.at(math.Min(c.route.length, c.speed*tau))
	return destination(c.lat, c.lng, c.heading-math.Atan2(l, f)*180/math.Pi, math.Hypot(f, l))
}

func (c circuit) sample(t float64) sample {
	if t > c.airborne {
		return sample{latitude: c.lat, longitude: c.lng, altitude: c.elevation, status: safeskynetwork.Grounded}
	}
	tau := t
	lat, lng := c.at(tau)
	// The course looks one second ahead, or one second back at the end of the route.
	pLat, pLng, nLat, nLng := lat, lng, 0.0, 0.0
	if tau+1 <= c.airborne {
		nLat, nLng = c.at(tau + 1)
	} else {
		pLat, pLng = c.at(tau - 1)
		nLat, nLng = lat, lng
	}
	altitude, verticalRate := c.elevation+c.height, 0.0
	if tau < c.climb {
		altitude, verticalRate = c.elevation+climbRate*tau, climbRate
	} else if tau > c.airborne-c.climb {
		altitude, verticalRate = c.elevation+climbRate*(c.airborne-tau), -climbRate
	}
	return sample{latitude: lat, longitude: lng, altitude: altitude, groundSpeed: c.speed, course: bearing(pLat, pLng, nLat, nLng),
		verticalRate: verticalRate, status: safeskynetwork.Airborne, airborne: true, airborneSeconds: tau}
}

// applyFault reproduces one classic mistake on what the aircraft reports (API specification 4.7), and returns the
// id to send with it.
func applyFault(fault string, p sample, id string, t float64, c circuit) (sample, string) {
	switch fault {
	case "knots":
		p.groundSpeed *= 1.944
	case "feet":
		p.altitude *= 3.281
	case "ellipsoid":
		p.altitude += 45
	case "fpm":
		p.verticalRate *= 196.85
	case "jump":
		if p.airborne && p.airborneSeconds > 0 && math.Mod(math.Round(p.airborneSeconds), 120) == 0 {
			p.latitude, p.longitude = destination(p.latitude, p.longitude, 90, 2000)
		}
	case "new-id":
		// A device that regenerates its id halfway keeps the new one until it is switched off.
		if t > c.airborne/2 {
			id += "-2"
		}
	}
	return p, id
}

func main() { os.Exit(run()) }

func run() int {
	flags := flag.NewFlagSet("demo_circuit", flag.ExitOnError)
	flags.Usage = func() {
		fmt.Fprintln(flags.Output(), "Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,")
		fmt.Fprintln(flags.Output(), "a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.")
		fmt.Fprintln(flags.Output(), "\nUsage: go run ./examples/demo_circuit [options]")
		flags.PrintDefaults()
	}
	key := flags.String("key", os.Getenv("SAFESKY_NETWORK_KEY"), "a sandbox key, ssn_test_...")
	lat := flags.Float64("lat", 50.56814, "airfield latitude, degrees (Baisy-Thy EBBY)")
	lng := flags.Float64("lng", 4.435219, "airfield longitude, degrees")
	elevation := flags.Float64("elevation", 160, "airfield elevation, metres AMSL (above mean sea level)")
	heading := flags.Float64("heading", 250, "take off and landing heading, degrees true")
	height := flags.Float64("height", 400, "height of the tour above the airfield, metres")
	speed := flags.Float64("speed", 30, "ground speed in the air, metres per second")
	minutes := flags.Float64("minutes", 16, "time in the air, the route scaled to it")
	interval := flags.Float64("interval", 1, "seconds between two positions (1 at least)")
	id := flags.String("id", "demo-circuit-1", "your identifier for the aircraft")
	aircraftType := flags.String("type", "MOTORPLANE", "aircraft type, for example GLIDER or PARA_GLIDER")
	fault := flags.String("fault", "", "reproduce one classic mistake: "+strings.Join(faults, ", "))
	transport := flags.String("transport", "udp", "udp, as an app on board sends; https for a desk test")
	layout := flags.String("layout", "binary", "UDP layout, binary or text")
	_ = flags.Parse(os.Args[1:])

	if !strings.HasPrefix(*key, "ssn_test_") {
		fmt.Fprintln(os.Stderr, "Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.")
		return 2
	}
	if *interval < 1 {
		fmt.Fprintln(os.Stderr, "--interval: 1 second at least, the cadence the API accepts per aircraft.")
		return 2
	}
	if *speed <= 0 || *minutes <= 0 {
		fmt.Fprintln(os.Stderr, "--speed and --minutes: above 0.")
		return 2
	}
	if *transport == "auto" {
		fmt.Fprintln(os.Stderr, "--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.")
		return 2
	}
	if *transport != "udp" && *transport != "https" {
		fmt.Fprintln(os.Stderr, "--transport: udp or https.")
		return 2
	}
	if *layout != "binary" && *layout != "text" {
		fmt.Fprintln(os.Stderr, "--layout: binary or text.")
		return 2
	}
	if *fault != "" {
		known := false
		for _, f := range faults {
			known = known || f == *fault
		}
		if !known {
			fmt.Fprintf(os.Stderr, "--fault: one of %s.\n", strings.Join(faults, ", "))
			return 2
		}
	}

	// Every position goes over the chosen transport: UDP, as an app on board sends, or HTTPS for a desk test.
	clientTransport := safeskynetwork.UDP
	if *transport == "https" {
		clientTransport = safeskynetwork.HTTPS
	}
	client, err := safeskynetwork.NewClient(*key, safeskynetwork.WithTransport(clientTransport),
		safeskynetwork.WithUDPLayout(safeskynetwork.UDPLayout(*layout)))
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 2
	}
	defer client.Close()

	ctx := context.Background()
	c := makeCircuit(*lat, *lng, *elevation, *heading, *height, *speed, *minutes)
	startedAt := time.Now()
	sent := 0
	over := strings.ToUpper(*transport)
	if *transport != "https" {
		over += " (" + *layout + ")"
	}
	if *fault != "" {
		over += fmt.Sprintf(", with the fault %q", *fault)
	}
	fmt.Printf("Flying %.0f minutes from %g, %g (%g m) as %s over %s.\n", math.Round(c.airborne/60), *lat, *lng, *elevation, *id, over)
	for step := 0; ; step++ {
		t := float64(step) * *interval
		if t > c.total {
			break
		}
		p, pID := applyFault(*fault, c.sample(t), *id, t, c)
		now := time.Now()
		position := safeskynetwork.Position{
			ID: pID, Latitude: p.latitude, Longitude: p.longitude, Altitude: math.Round(p.altitude),
			GroundSpeed: math.Round(p.groundSpeed*10) / 10, Course: math.Round(p.course*10) / 10, AircraftType: *aircraftType,
			Status: p.status, VerticalRate: safeskynetwork.Float(math.Round(p.verticalRate*10) / 10),
			CallSign: callSign, LastUpdate: now.Unix(),
		}
		result, err := client.SendPosition(ctx, position, safeskynetwork.Via(clientTransport))
		var refused *safeskynetwork.RefusedError
		if errors.As(err, &refused) {
			fmt.Fprintf(os.Stderr, "Refused: %s (%s): %s\n", refused.Reason, refused.Field, refused.Message)
			return 1
		} else if err != nil {
			fmt.Fprintln(os.Stderr, err)
			return 1
		}
		sent++
		state := fmt.Sprintf("%d aircraft around", len(result.Traffic))
		if result.Accepted == nil {
			state = "no answer"
			if result.Link != nil {
				state += " (link " + string(result.Link.State) + ")"
			}
		}
		var nearest *safeskynetwork.TrafficItem
		for i, t := range result.Traffic {
			if t.Distance != nil && (nearest == nil || *t.Distance < *nearest.Distance) {
				nearest = &result.Traffic[i]
			}
		}
		if nearest != nil {
			name := nearest.CallSign
			if name == "" {
				name = nearest.ID
			}
			state += fmt.Sprintf(", nearest %s at %.1f km", name, *nearest.Distance/1000)
		}
		fmt.Printf("%s %-8s %.5f %.5f %.0f m %s\n", time.Now().Format("15:04:05"), strings.ToLower(position.Status),
			position.Latitude, position.Longitude, position.Altitude, state)
		// Stay on the planned clock, whatever a request took.
		planned := startedAt.Add(time.Duration(float64(step+1) * *interval * float64(time.Second)))
		if wait := time.Until(planned); wait > 0 {
			time.Sleep(wait)
		}
	}
	fmt.Printf("Landed after %d positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.\n", sent)
	return 0
}
