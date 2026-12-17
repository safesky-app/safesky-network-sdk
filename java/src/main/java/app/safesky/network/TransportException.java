package app.safesky.network;

/** The API could not be reached, after the retries. */
public class TransportException extends SafeSkyNetworkException {

    private static final long serialVersionUID = 1L;

    public TransportException(String message) {
        super(message);
    }

    public TransportException(String message, Throwable cause) {
        super(message, cause);
    }
}
