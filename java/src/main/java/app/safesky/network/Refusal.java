package app.safesky.network;

import java.util.Objects;

/**
 * Why the API refused a message: {@code reason} is a stable key (API specification 4.6), {@code field} names the
 * offending field when there is one ({@code null} otherwise), {@code message} explains it in plain words.
 */
public final class Refusal {

    private final int status;
    private final String reason;
    private final String field;
    private final String message;

    public Refusal(int status, String reason, String field, String message) {
        this.status = status;
        this.reason = reason == null ? "" : reason;
        this.field = field;
        this.message = message == null ? "" : message;
    }

    /** The HTTP status code (400 for a refusal of the text UDP layout, which carries none). */
    public int status() {
        return status;
    }

    /** A stable key you can test in code, for example {@code units} or {@code signature}. */
    public String reason() {
        return reason;
    }

    /** The offending field, or {@code null}. */
    public String field() {
        return field;
    }

    /** A plain explanation for your logs. Its wording may change. */
    public String message() {
        return message;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Refusal)) {
            return false;
        }
        Refusal r = (Refusal) o;
        return status == r.status && reason.equals(r.reason) && Objects.equals(field, r.field)
                && message.equals(r.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(status, reason, field, message);
    }

    @Override
    public String toString() {
        return status + " " + reason + (field != null ? " (" + field + ")" : "") + ": " + message;
    }
}
