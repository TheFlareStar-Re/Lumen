package cn.star.lumen.light.runtime;

/**
 * Coordinates delayed coalescing and early threshold flushing for light publication batches.
 * Encodes dispatch actions as primitive longs to avoid per-queue allocations.
 */
public final class PublishCoalesceController {
    public static final long ACTION_NONE = -1L;
    public static final long ACTION_IMMEDIATE = 0L;

    private static final int STATE_IDLE = 0;
    private static final int STATE_DELAYED = 1;
    private static final int STATE_DISPATCHED = 2;

    private int state = STATE_IDLE;
    private long delayedToken = 0L;
    private boolean closing = false;

    public synchronized long onTasksQueued(int pendingCount, long coalesceNanos, int flushThreshold) {
        if (pendingCount <= 0) {
            return ACTION_NONE;
        }
        if (this.closing || coalesceNanos <= 0L || pendingCount >= Math.max(1, flushThreshold)) {
            if (this.state == STATE_DISPATCHED) {
                return ACTION_NONE;
            }
            this.state = STATE_DISPATCHED;
            this.delayedToken++;
            return ACTION_IMMEDIATE;
        }
        if (this.state == STATE_IDLE) {
            this.state = STATE_DELAYED;
            return ++this.delayedToken;
        }
        return ACTION_NONE;
    }

    public synchronized boolean tryFireDelayed(long token) {
        if (this.state == STATE_DELAYED && this.delayedToken == token) {
            this.state = STATE_DISPATCHED;
            return true;
        }
        return false;
    }

    public synchronized long onDrainFinished(int remainingCount, long coalesceNanos, int flushThreshold) {
        this.state = STATE_IDLE;
        return onTasksQueued(remainingCount, coalesceNanos, flushThreshold);
    }

    public synchronized long onClose(int pendingCount) {
        this.closing = true;
        if (pendingCount > 0 && this.state != STATE_DISPATCHED) {
            this.state = STATE_DISPATCHED;
            this.delayedToken++;
            return ACTION_IMMEDIATE;
        }
        return ACTION_NONE;
    }
}
