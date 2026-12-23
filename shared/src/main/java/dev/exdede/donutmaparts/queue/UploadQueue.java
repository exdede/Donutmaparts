package dev.exdede.donutmaparts.queue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Pure state machine for the upload pipeline. Not thread safe by itself,
 * callers synchronize (the mod uses it from the client thread plus HTTP
 * callbacks, so all public methods are synchronized).
 */
public class UploadQueue {
    public static final long[] BACKOFF_MILLIS = {10_000, 30_000, 120_000, 300_000};

    private final LongSupplier clockMillis;
    private final Deque<MapCapture> queued = new ArrayDeque<>();
    private final Map<Integer, CaptureState> states = new HashMap<>();
    private final Map<Integer, Integer> attempts = new HashMap<>();
    private final List<MapCapture> retryPool = new ArrayList<>();
    private final List<MapCapture> failed = new ArrayList<>();
    // Taken by takeBatch, no result yet.
    private final List<MapCapture> inFlight = new ArrayList<>();
    private long lastFlushMillis;
    private long retryNotBeforeMillis;
    // The wall asked for a pause. Unlike the retry delay this holds back new maps too.
    private long pausedUntilMillis;
    private int pausesInARow;

    public UploadQueue(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
        this.lastFlushMillis = clockMillis.getAsLong();
    }

    public synchronized void enqueue(MapCapture c) {
        queued.addLast(c);
        states.put(c.mapId(), CaptureState.QUEUED);
    }

    public synchronized boolean shouldFlush(int minItems, long intervalMillis) {
        if (pendingReady() == 0) return false;
        if (pendingReady() >= minItems) return true;
        return clockMillis.getAsLong() - lastFlushMillis >= intervalMillis;
    }

    private boolean paused() {
        return clockMillis.getAsLong() < pausedUntilMillis;
    }

    private int pendingReady() {
        if (paused()) return 0;
        int retryReady = clockMillis.getAsLong() >= retryNotBeforeMillis ? retryPool.size() : 0;
        return queued.size() + retryReady;
    }

    public synchronized List<MapCapture> takeBatch(int max) {
        List<MapCapture> batch = new ArrayList<>();
        if (paused()) return batch;
        if (clockMillis.getAsLong() >= retryNotBeforeMillis && !retryPool.isEmpty()) {
            for (MapCapture c : retryPool) {
                if (batch.size() >= max) break;
                batch.add(c);
            }
            retryPool.removeAll(batch);
        }
        while (batch.size() < max && !queued.isEmpty()) {
            batch.add(queued.pollFirst());
        }
        for (MapCapture c : batch) states.put(c.mapId(), CaptureState.UPLOADING);
        inFlight.addAll(batch);
        if (!batch.isEmpty()) lastFlushMillis = clockMillis.getAsLong();
        return batch;
    }

    /**
     * The batch may be any part of a taken one. Captures that are no longer
     * in flight already had their result and are skipped.
     */
    public synchronized void onBatchResult(List<MapCapture> batch, boolean transportOk) {
        if (transportOk) {
            pausesInARow = 0;
            for (MapCapture c : batch) {
                if (!inFlight.remove(c)) continue;
                states.put(c.mapId(), CaptureState.UPLOADED);
                attempts.remove(c.mapId());
            }
            return;
        }
        long maxDelay = 0;
        for (MapCapture c : batch) {
            if (!inFlight.remove(c)) continue;
            int attempt = attempts.merge(c.mapId(), 1, Integer::sum);
            if (attempt > BACKOFF_MILLIS.length) {
                states.put(c.mapId(), CaptureState.FAILED);
                failed.add(c);
            } else {
                states.put(c.mapId(), CaptureState.RETRY);
                retryPool.add(c);
                maxDelay = Math.max(maxDelay, BACKOFF_MILLIS[attempt - 1]);
            }
        }
        if (maxDelay > 0) {
            retryNotBeforeMillis = clockMillis.getAsLong() + maxDelay;
        }
    }

    /**
     * The wall is fine but takes no maps right now. Every map is kept, however
     * often this happens, and nothing is sent until the pause is over. The
     * pause is what the wall asked for, but at least the usual backoff.
     */
    public synchronized void onTryLater(List<MapCapture> batch, long retryAfterMillis) {
        for (MapCapture c : batch) {
            if (!inFlight.remove(c)) continue;
            states.put(c.mapId(), CaptureState.RETRY);
            retryPool.add(c);
        }
        long wait = retryAfterMillis;
        // Several batches can be out at once; together they are one refusal.
        if (!paused()) {
            wait = Math.max(wait, BACKOFF_MILLIS[Math.min(pausesInARow, BACKOFF_MILLIS.length - 1)]);
            pausesInARow++;
        }
        pausedUntilMillis = Math.max(pausedUntilMillis, clockMillis.getAsLong() + wait);
    }

    public synchronized void setDisplayState(int mapId, CaptureState state) {
        states.put(mapId, state);
    }

    public synchronized CaptureState stateOf(int mapId) {
        return states.get(mapId);
    }

    public synchronized Integer queuePositionOf(int mapId) {
        int pos = 1;
        for (MapCapture c : queued) {
            if (c.mapId() == mapId) return pos;
            pos++;
        }
        return null;
    }

    public synchronized int pendingCount() {
        return queued.size() + retryPool.size();
    }

    /** Copy of every capture without a confirmed upload. Removes nothing. */
    public synchronized List<MapCapture> unconfirmed() {
        List<MapCapture> out = new ArrayList<>(failed);
        out.addAll(retryPool);
        out.addAll(inFlight);
        out.addAll(queued);
        return out;
    }
}
