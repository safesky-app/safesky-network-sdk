package app.safesky.network;

/**
 * Base class of every exception of this library.
 *
 * <p>The exceptions are unchecked: a refusal or an unreachable API is not something every call site can
 * recover from, and an integration usually handles them in one place (log the refusal, send the next position
 * at the usual interval). Catch {@link RefusedException} to read the {@link Refusal}, {@link TransportException}
 * for an API that could not be reached. Wrong values given to the library raise
 * {@link IllegalArgumentException} before anything is sent.
 */
public class SafeSkyNetworkException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SafeSkyNetworkException(String message) {
        super(message);
    }

    public SafeSkyNetworkException(String message, Throwable cause) {
        super(message, cause);
    }
}
