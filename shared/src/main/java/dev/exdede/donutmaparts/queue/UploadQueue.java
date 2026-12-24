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

    /** 16 KB each, so 32 MB in memory and 44 MB on disk at most. */
    public static final int MAX_UNSENT = 2_000;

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
    // Goes up whenever unconfirmed() gains or loses a map.
    private long changes;

    public UploadQueue(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
        this.lastFlushMillis = clockMillis.getAsLong();
    }

    /** When full, the map waiting longest makes room. It is captured again the next time it is seen. */
    public synchronized void enqueue(MapCapture c) {
        if (failed.size() + retryPool.size() + inFlight.size() + queued.size() >= MAX_UNSENT) dropOldest();
        queued.addLast(c);
        states.put(c.mapId(), CaptureState.QUEUED);
        changes++;
    }

    private void dropOldest() {
        MapCapture oldest = !failed.isEmpty() ? failed.remove(0)
            : !retryPool.isEmpty() ? retryPool.remove(0)
            : queued.pollFirst();
        if (oldest == null) return; // everything is being sent right now
        states.remove(oldest.mapId());
        attempts.remove(oldest.mapId());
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
                finish(c, CaptureState.UPLOADED);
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
     * The wall calls the request invalid. That may be the wall's own fault, so
     * the maps are kept for the next launch, but not sent again in this one.
     */
    public synchronized void onRefused(List<MapCapture> batch) {
        for (MapCapture c : batch) {
            if (!inFlight.remove(c)) continue;
            states.put(c.mapId(), CaptureState.FAILED);
            failed.add(c);
        }
    }

    private void finish(MapCapture c, CaptureState state) {
        if (!inFlight.remove(c)) return;
        states.put(c.mapId(), state);
        attempts.remove(c.mapId());
        changes++;
    }

    /**
     * The wall takes no maps right now, or is down. Every map is kept, however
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

    /** The same number as before means unconfirmed() still holds the same maps. */
    public synchronized long changes() {
        return changes;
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
