package app.safesky.network;

import java.util.Objects;

/** One position of a batch the API refused, with its index in the list you sent. */
public final class RefusedPosition {

    private final int index;
    private final String id;
    private final String reason;
    private final String field;
    private final String message;

    RefusedPosition(int index, String id, String reason, String field, String message) {
        this.index = index;
        this.id = id;
        this.reason = reason == null ? "" : reason;
        this.field = field;
        this.message = message == null ? "" : message;
    }

    /** The place of the position in the whole list given to {@code sendPositions}, from 0. */
    public int index() {
        return index;
    }

    public String id() {
        return id;
    }

    /** A stable key you can test in code, for example {@code units} or {@code cadence}. */
    public String reason() {
        return reason;
    }

    /** The offending field, or {@code null}. */
    public String field() {
        return field;
    }

    public String message() {
        return message;
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof RefusedPosition)) {
            return false;
        }
        RefusedPosition r = (RefusedPosition) o;
        return index == r.index && Objects.equals(id, r.id) && reason.equals(r.reason)
                && Objects.equals(field, r.field) && message.equals(r.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(index, id, reason, field, message);
    }

    @Override
    public String toString() {
        return "#" + index + " " + id + " " + reason + (field != null ? " (" + field + ")" : "") + ": " + message;
    }
}
