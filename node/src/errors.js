// Errors raised by the client. Invalid arguments (a key without its prefix, a position the API would refuse
// for its shape) raise a TypeError before anything is sent.

/** Base class of every error of this library. */
export class SafeSkyNetworkError extends Error {
  constructor(message, options) {
    super(message, options);
    this.name = 'SafeSkyNetworkError';
  }
}

/** The API refused the request. `reason` is a stable key you can test in code. */
export class RefusedError extends SafeSkyNetworkError {
  constructor(refusal) {
    super(`${refusal.status} ${refusal.reason}: ${refusal.message}`);
    this.name = 'RefusedError';
    /** `{ status, reason, field, message }` as the API sent them. */
    this.refusal = refusal;
  }

  get status() { return this.refusal.status; }

  get reason() { return this.refusal.reason; }

  get field() { return this.refusal.field; }
}

/** The API still answered 429 after the library waited as asked. `retryAfter` is in seconds, or null. */
export class RateLimitedError extends RefusedError {
  constructor(refusal, retryAfter) {
    super(refusal);
    this.name = 'RateLimitedError';
    this.retryAfter = retryAfter;
  }
}

/** The API could not be reached, after the retries. `status` is set when it answered 502, 503 or 504. */
export class TransportError extends SafeSkyNetworkError {
  constructor(message, options = {}) {
    super(message, options.cause !== undefined ? { cause: options.cause } : undefined);
    this.name = 'TransportError';
    this.status = options.status ?? null;
  }
}
