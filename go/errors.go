package safeskynetwork

import (
	"fmt"
	"time"
)

// Error is implemented by every error the API or the network causes: *RefusedError, *RateLimitedError and
// *TransportError. Test for it with errors.As:
//
//	var e safeskynetwork.Error
//	if errors.As(err, &e) { ... }
//
// A *ValidationError (a message the library refuses before sending) is not an Error: it is a mistake in the
// calling code, as a ValueError is in the Python library.
type Error interface {
	error
	safeSkyNetworkError()
}

// RefusedError says the API refused the request. Reason is a stable key you can test in code.
type RefusedError struct {
	Refusal
}

func (e *RefusedError) Error() string {
	return fmt.Sprintf("%d %s: %s", e.Status, e.Reason, e.Message)
}

func (*RefusedError) safeSkyNetworkError() {}

// RateLimitedError says the API still answered 429 after the library waited as asked. It is a kind of
// refusal: errors.As finds a *RefusedError in it too. RetryAfter is what the API asked for last, nil when it
// did not say.
type RateLimitedError struct {
	RefusedError
	RetryAfter *time.Duration
}

func (e *RateLimitedError) Error() string { return e.RefusedError.Error() }

// Unwrap gives the refusal, so that errors.As(err, &refused) with a *RefusedError target succeeds.
func (e *RateLimitedError) Unwrap() error { return &e.RefusedError }

// TransportError says the API could not be reached, after the retries. Status is the last HTTP status when
// the API answered 502, 503 or 504, 0 when it did not answer at all. Err is the underlying error.
type TransportError struct {
	Op     string
	Status int
	Err    error
	hint   string
}

func (e *TransportError) Error() string {
	msg := e.Op + ": "
	if e.Err != nil {
		msg += e.Err.Error()
	} else {
		msg += fmt.Sprintf("HTTP %d", e.Status)
	}
	if e.hint != "" {
		msg += ". " + e.hint
	}
	return msg
}

func (e *TransportError) Unwrap() error { return e.Err }

func (*TransportError) safeSkyNetworkError() {}

// ValidationError says the library refused a position or an option before sending anything.
type ValidationError struct {
	Field   string
	Message string
}

func (e *ValidationError) Error() string { return e.Field + ": " + e.Message }
