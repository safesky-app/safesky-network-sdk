package app.safesky.network;

import java.util.Collections;
import java.util.List;

/**
 * The outcome of {@link SafeSkyNetworkClient#sendPositions(java.util.List)}: how many positions were kept, and
 * the refused ones with their index in the list you sent.
 */
public final class BatchResult {

    private final int acceptedCount;
    private final List<RefusedPosition> refused;

    BatchResult(int acceptedCount, List<RefusedPosition> refused) {
        this.acceptedCount = acceptedCount;
        this.refused = Collections.unmodifiableList(refused);
    }

    public int acceptedCount() {
        return acceptedCount;
    }

    public List<RefusedPosition> refused() {
        return refused;
    }

    @Override
    public String toString() {
        return "BatchResult{acceptedCount=" + acceptedCount + ", refused=" + refused + "}";
    }
}
