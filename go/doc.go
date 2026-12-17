// Package safeskynetwork is the client for the SafeSky Network API: send positions and receive the traffic
// around them over UDP or HTTPS.
//
//	client, err := safeskynetwork.NewClient("ssn_test_...")
//	if err != nil {
//		log.Fatal(err)
//	}
//	defer client.Close()
//	result, err := client.SendPosition(ctx, safeskynetwork.Position{
//		ID: "my-aircraft-1", Latitude: 50.6943, Longitude: 4.3907, Altitude: 450,
//		GroundSpeed: 42, Course: 270, AircraftType: "MOTORPLANE",
//	})
//
// The client signs every message (SS-HMAC), waits when the API asks it to, retries what is worth retrying,
// sends at most one position per second per aircraft and puts together replies cut into several datagrams.
// A key that starts with ssn_test_ reaches the sandbox, one that starts with ssn_live_ the live Network.
//
// A Client is safe for concurrent use by several goroutines.
//
// Documentation: https://developers.safesky-network.com/docs
package safeskynetwork

// Version is the version of this library.
const Version = "0.3.0"

const userAgent = "safesky-network-go/" + Version
