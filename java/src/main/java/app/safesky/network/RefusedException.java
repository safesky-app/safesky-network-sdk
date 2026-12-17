package app.safesky.network;

/** The API refused the request. {@link #reason()} is a stable key you can test in code. */
public class RefusedException extends SafeSkyNetworkException {

    private static final long serialVersionUID = 1L;

    private final Refusal refusal;

    public RefusedException(Refusal refusal) {
        super(refusal.status() + " " + refusal.reason() + ": " + refusal.message());
        this.refusal = refusal;
    }

    public Refusal refusal() {
        return refusal;
    }

    /** The stable key of the refusal, for example {@code units}, {@code signature} or {@code cadence}. */
    public String reason() {
        return refusal.reason();
    }

    /** The HTTP status code, 400 for a refusal of the text UDP layout. */
    public int status() {
        return refusal.status();
    }

    /** The offending field, or {@code null}. */
    public String field() {
        return refusal.field();
    }
}
