package app.safesky.network;

/**
 * The API still answered 429 after the library waited as asked, as many times as {@code maxRetries} allows.
 * {@link #retryAfter()} is in seconds, {@code null} when the API gave none.
 */
public class RateLimitedException extends RefusedException {

    private static final long serialVersionUID = 1L;

    private final Double retryAfter;

    public RateLimitedException(Refusal refusal, Double retryAfter) {
        super(refusal);
        this.retryAfter = retryAfter;
    }

    /** The seconds the API asked to wait, capped at 300, or {@code null}. */
    public Double retryAfter() {
        return retryAfter;
    }
}
