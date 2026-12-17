package safeskynetwork

// The messages of the SafeSky Network API (API specification 4.2, 4.4 and 4.6).

import (
	"encoding/json"
	"math"
	"slices"
	"strings"
	"time"
)

// Status values of a position.
const (
	Airborne = "AIRBORNE"
	Grounded = "GROUNDED"
)

// SendableTypes are the aircraft types a client may send (specification 4.4): every type but MILITARY,
// STATIC_OBJECT and SLACKLINE. A drone sends its position with UAV like any other aircraft.
var SendableTypes = []string{
	"UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
	"AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV",
}

// TypeCodes are the frozen type codes of the UDP layouts (specification 5.2): the code of a type is its index.
// A code never changes meaning.
var TypeCodes = []string{
	"UNKNOWN", "GLIDER", "PARA_GLIDER", "HAND_GLIDER", "HELICOPTER", "UAV", "PARACHUTE", "MOTORPLANE", "JET",
	"AIRSHIP", "BALLOON", "GYROCOPTER", "FLEX_WING_TRIKES", "PARA_MOTOR", "THREE_AXES_LIGHT_PLANE", "PAV", "MILITARY",
	"STATIC_OBJECT", "SLACKLINE",
}

var typeCodes = func() map[string]int {
	m := make(map[string]int, len(TypeCodes))
	for i, name := range TypeCodes {
		m[name] = i
	}
	return m
}()

// TypeCode returns the UDP code of an aircraft type, and false when the type is not known.
func TypeCode(aircraftType string) (int, bool) {
	code, ok := typeCodes[aircraftType]
	return code, ok
}

// TypeName returns the aircraft type of a UDP code, UNKNOWN for a code not known.
func TypeName(code int) string {
	if code >= 0 && code < len(TypeCodes) {
		return TypeCodes[code]
	}
	return "UNKNOWN"
}

// Float returns a pointer to v, for the optional fields of a Position.
func Float(v float64) *float64 { return &v }

// Position is one position of one aircraft.
//
// Units: degrees for Latitude, Longitude and Course (true), metres above mean sea level for Altitude, metres
// per second for GroundSpeed and VerticalRate, metres for the accuracies. LastUpdate is the time of the fix in
// seconds since the epoch (UTC); left at 0, it is set when the position is sent. Status left empty means
// AIRBORNE. ID is your own stable identifier for the aircraft, at most 20 characters, never personal data.
// RfIDs lists at most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).
// Optional fields left nil or empty are not sent.
type Position struct {
	ID               string   `json:"id"`
	Latitude         float64  `json:"latitude"`
	Longitude        float64  `json:"longitude"`
	Altitude         float64  `json:"altitude"`
	LastUpdate       int64    `json:"last_update"`
	GroundSpeed      float64  `json:"ground_speed"`
	Course           float64  `json:"course"`
	AircraftType     string   `json:"aircraft_type"`
	Status           string   `json:"status"`
	VerticalRate     *float64 `json:"vertical_rate,omitempty"`
	CallSign         string   `json:"call_sign,omitempty"`
	RfIDs            []string `json:"rf_ids,omitempty"`
	Accuracy         *float64 `json:"accuracy,omitempty"`
	AltitudeAccuracy *float64 `json:"altitude_accuracy,omitempty"`
}

// stamped returns this position with LastUpdate set to now when it was left at 0, and Status set to
// AIRBORNE when it was left empty.
func (p Position) stamped() Position {
	if p.LastUpdate == 0 {
		p.LastUpdate = time.Now().Unix()
	}
	if p.Status == "" {
		p.Status = Airborne
	}
	return p
}

func isASCII(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] > 0x7f {
			return false
		}
	}
	return true
}

func finite(values ...float64) bool {
	for _, v := range values {
		if math.IsNaN(v) || math.IsInf(v, 0) {
			return false
		}
	}
	return true
}

// Validate checks what the library can check before sending. The API checks everything again.
// An empty Status counts as AIRBORNE.
func (p Position) Validate() error {
	if p.ID == "" || len(p.ID) > 20 {
		return &ValidationError{Field: "id", Message: "1 to 20 printable ASCII characters without spaces"}
	}
	for i := 0; i < len(p.ID); i++ {
		if p.ID[i] <= 0x20 || p.ID[i] >= 0x7f {
			return &ValidationError{Field: "id", Message: "1 to 20 printable ASCII characters without spaces"}
		}
	}
	if !(p.Latitude >= -90 && p.Latitude <= 90) || !(p.Longitude >= -180 && p.Longitude <= 180) {
		return &ValidationError{Field: "latitude", Message: "latitude or longitude out of range"}
	}
	if !finite(p.Altitude, p.GroundSpeed, p.Course) {
		return &ValidationError{Field: "altitude", Message: "altitude, ground_speed and course must be finite numbers"}
	}
	for _, v := range []*float64{p.VerticalRate, p.Accuracy, p.AltitudeAccuracy} {
		if v != nil && !finite(*v) {
			return &ValidationError{Field: "vertical_rate", Message: "vertical_rate and the accuracies must be finite numbers"}
		}
	}
	if !slices.Contains(SendableTypes, p.AircraftType) {
		return &ValidationError{Field: "aircraft_type", Message: "one of " + strings.Join(SendableTypes, ", ")}
	}
	if p.Status != "" && p.Status != Airborne && p.Status != Grounded {
		return &ValidationError{Field: "status", Message: "AIRBORNE or GROUNDED"}
	}
	if len(p.RfIDs) > 3 {
		return &ValidationError{Field: "rf_ids", Message: "at most 3"}
	}
	for _, rf := range p.RfIDs {
		if !isASCII(rf) {
			return &ValidationError{Field: "rf_ids", Message: "ASCII characters only"}
		}
	}
	if !isASCII(p.CallSign) {
		return &ValidationError{Field: "call_sign", Message: "ASCII characters only"}
	}
	return nil
}

// TrafficItem is one aircraft around you, or one advisory (an activity announced in an area, most often a drone
// operation, specification 4.9). ID is the identifier the Network shows, never the sender's own id. Altitude is
// nil when it is not known. Distance is in metres from the point you sent or asked about, nil for an area
// query. CallSign and TransponderType are empty when not known. An advisory has TransponderType ADVISORY, its
// position at the centre of the area, its altitude the maximum altitude of the activity, and its Advisory: over
// HTTPS the radius, the remarks and the outline; over UDP the radius only, when the reply carries it (nil
// otherwise). Aircraft have no Advisory. The library returns advisories in the Advisories list of a result, never
// in Traffic.
type TrafficItem struct {
	ID              string    `json:"id"`
	Latitude        float64   `json:"latitude"`
	Longitude       float64   `json:"longitude"`
	Altitude        *float64  `json:"altitude,omitempty"`
	LastUpdate      int64     `json:"last_update"`
	GroundSpeed     float64   `json:"ground_speed"`
	Course          float64   `json:"course"`
	AircraftType    string    `json:"aircraft_type"`
	Status          string    `json:"status"`
	VerticalRate    *float64  `json:"vertical_rate,omitempty"`
	CallSign        string    `json:"call_sign,omitempty"`
	TransponderType string    `json:"transponder_type,omitempty"`
	Distance        *float64  `json:"distance,omitempty"`
	Advisory        *Advisory `json:"advisory,omitempty"`
}

// Advisory is the area an advisory announces (specification 4.9). Radius is in metres from the item's position:
// a circle of this radius always holds the whole area. Remarks is the operator's free text, empty when none was
// given. Area is the outline as a GeoJSON geometry (a Polygon or a MultiPolygon), nil when the operator declared
// a point only. Over HTTPS it carries all three; over UDP, the radius only, when the reply carries it (Remarks
// empty and Area nil).
type Advisory struct {
	Radius  int            `json:"radius"`
	Remarks string         `json:"remarks,omitempty"`
	Area    map[string]any `json:"area,omitempty"`
}

// IsAdvisory is true when the item is an advisory rather than an aircraft (TransponderType ADVISORY, whatever
// the case).
func (t TrafficItem) IsAdvisory() bool {
	return strings.EqualFold(t.TransponderType, advisoryTransponder)
}

const advisoryTransponder = "ADVISORY"

// splitAdvisories gives one shape to every answer: the aircraft of traffic, and the advisories, those the API
// returned apart followed by any still among the aircraft (an older server, or a UDP reply). Neither list is nil.
func splitAdvisories(traffic, advisories []TrafficItem) (aircraft, all []TrafficItem) {
	aircraft = make([]TrafficItem, 0, len(traffic))
	all = make([]TrafficItem, 0, len(advisories))
	all = append(all, advisories...)
	for _, item := range traffic {
		if item.IsAdvisory() {
			all = append(all, item)
		} else {
			aircraft = append(aircraft, item)
		}
	}
	return aircraft, all
}

// UnmarshalJSON reads a traffic item of the API, with UNKNOWN and AIRBORNE when the type or status is absent.
func (t *TrafficItem) UnmarshalJSON(data []byte) error {
	type plain TrafficItem
	var v plain
	if err := json.Unmarshal(data, &v); err != nil {
		return err
	}
	if v.AircraftType == "" {
		v.AircraftType = "UNKNOWN"
	}
	if v.Status == "" {
		v.Status = Airborne
	}
	*t = TrafficItem(v)
	return nil
}

// Refusal says why the API refused a message: Reason is a stable key (specification 4.6), Field names the
// offending field when there is one (empty otherwise), Message explains it in plain words.
type Refusal struct {
	Status  int    `json:"status"`
	Reason  string `json:"reason"`
	Field   string `json:"field"`
	Message string `json:"message"`
}

// Transport is the way a position travels.
type Transport string

// The two transports.
const (
	UDP   Transport = "udp"
	HTTPS Transport = "https"
)

// UDPLayout is the layout of a datagram.
type UDPLayout string

// The two UDP layouts.
const (
	Binary UDPLayout = "binary"
	Text   UDPLayout = "text"
)

// SendResult is the outcome of Client.SendPosition.
//
// Accepted points to true when the API took the position, and is nil when no answer came back over UDP (the
// datagram or its reply was lost, or the API dropped a position sent too fast). Skipped is true when the
// library did not send at all because the same aircraft was sent less than the minimum interval ago, or a
// newer position of the same aircraft replaced this one while it waited; Traffic and Advisories then repeat the
// last ones received for it. Traffic holds aircraft only; Advisories holds the advisories around the position
// (specification 4.9), empty when there is none. Link is the UDP link as the client sees it after this send,
// nil over HTTPS.
type SendResult struct {
	Accepted   *bool
	Traffic    []TrafficItem
	Advisories []TrafficItem
	Transport  Transport
	Skipped    bool
	Link       *LinkStatus
}

// BatchRefusal is one refused position of a batch, with its Index in the list you sent.
type BatchRefusal struct {
	Index   int    `json:"index"`
	ID      string `json:"id"`
	Reason  string `json:"reason"`
	Field   string `json:"field"`
	Message string `json:"message"`
}

// BatchResult is the outcome of Client.SendPositions: how many positions were kept, and the refused ones.
type BatchResult struct {
	AcceptedCount int
	Refused       []BatchRefusal
}

// TrafficResult is the outcome of Client.Traffic and Client.TrafficInBox: the aircraft (Traffic), the advisories
// in the area (Advisories, specification 4.9, empty when there is none), and the limits the API applied (for
// example radius, max_radius, max_aircraft).
type TrafficResult struct {
	Traffic    []TrafficItem
	Advisories []TrafficItem
	Limits     map[string]any
}
