package app.safesky.network;

/**
 * What the app wants to hear from the link: every state change, and the rate limited offline warnings. Both are
 * called on the thread that sends; hand the value to your UI thread yourself. Override what you need.
 */
public interface LinkObserver {

    /** The link changed state. */
    default void stateChanged(LinkState state) {
    }

    /** An offline condition, at most once per {@link LinkSupervisionOptions#offlineWarningInterval()}. */
    default void warning(String message) {
    }
}
