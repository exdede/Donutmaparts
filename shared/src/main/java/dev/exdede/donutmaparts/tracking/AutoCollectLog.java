package dev.exdede.donutmaparts.tracking;

import dev.exdede.donutmaparts.net.BackendClient.CollectAnswer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Which maps auto-collection already sent, and which ones get another try:
 * the wall was busy, the request went wrong, or the map was seen for the first
 * time and its picture is not on the wall yet. Client thread only. Pure, no Minecraft
 * imports, unit tested.
 *
 * In-memory only, cleared on relaunch. The backend endpoint is idempotent
 * (INSERT OR IGNORE), so this only has to stop the same request from going out
 * every tick while one container stays open.
 */
final class AutoCollectLog {
    /** Wait before each further try. After the last one the map is left alone until a relaunch. */
    static final long[] RETRY_MILLIS = {10_000, 30_000, 120_000, 300_000};
    /** For a map the wall does not have. Somebody else may be uploading it at the moment. */
    static final long NOT_ON_WALL_MILLIS = 60_000;
    static final int MAX_WAITING = 500;
    /** Waiting maps go out one by one, so a full auction page does not hit a busy wall all at once. */
    static final long GAP_MILLIS = 500;

    private final Set<Integer> known = new HashSet<>();
    private final Map<Integer, Integer> retries = new HashMap<>();
    /** Map id to the earliest time for its next try. */
    private final Map<Integer, Long> waiting = new LinkedHashMap<>();
    /** Asked, no answer yet. A map is never asked for twice at once. */
    private final Set<Integer> inFlight = new HashSet<>();
    /** The wall did not have these, or there was no room for them in waiting. Left alone until uploaded or the visit ends. */
    private final Set<Integer> parked = new HashSet<>();
    /** Uploaded while the request for them was still in flight. */
    private final Set<Integer> uploadedMeanwhile = new HashSet<>();
    /** Not asked for again, unless the player links an account. */
    private final Set<Integer> refused = new HashSet<>();
    private long pausedUntilMillis;
    private long lastRetryMillis;
    private int visit;
    private boolean allowed;

    /**
     * Called every tick. Maps still waiting or parked when the player leaves
     * the server or switches the feature off are dropped, and count as never seen.
     */
    void sync(int visitNumber, boolean collectingAllowed) {
        if (visitNumber != visit || !collectingAllowed) {
            for (int mapId : waiting.keySet()) forget(mapId);
            waiting.clear();
            for (int mapId : parked) {
                if (!inFlight.contains(mapId)) forget(mapId);
            }
            parked.clear();
            uploadedMeanwhile.clear();
        }
        visit = visitNumber;
        allowed = collectingAllowed;
    }

    /** Already sent, or waiting for its next try. */
    boolean knows(int mapId) {
        return known.contains(mapId);
    }

    /** For a map not known yet. True: send it now. False: the wall is busy, it waits its turn. */
    boolean claim(int mapId, long nowMillis) {
        if (nowMillis >= pausedUntilMillis) {
            known.add(mapId);
            inFlight.add(mapId);
            return true;
        }
        if (waiting.size() < MAX_WAITING) {
            known.add(mapId);
            waiting.put(mapId, pausedUntilMillis);
        }
        return false;
    }

    /** The next waiting map to send again, or null when none is due. */
    Integer nextRetry(long nowMillis) {
        if (nowMillis < pausedUntilMillis || nowMillis - lastRetryMillis < GAP_MILLIS) return null;
        Iterator<Map.Entry<Integer, Long>> it = waiting.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Long> entry = it.next();
            if (nowMillis < entry.getValue()) continue;
            it.remove();
            lastRetryMillis = nowMillis;
            inFlight.add(entry.getKey());
            return entry.getKey();
        }
        return null;
    }

    /** visitNumber is the visit the request was sent in. */
    void onAnswer(int visitNumber, int mapId, CollectAnswer answer, long nowMillis) {
        inFlight.remove(mapId);
        boolean uploaded = uploadedMeanwhile.remove(mapId);
        if (answer.kind() == CollectAnswer.Kind.ADDED || answer.kind() == CollectAnswer.Kind.REFUSED) {
            retries.remove(mapId);
            parked.remove(mapId);
            if (answer.kind() == CollectAnswer.Kind.REFUSED) refused.add(mapId);
            return;
        }
        if (visitNumber != visit || !allowed) {
            forget(mapId);
            return;
        }
        if (answer.kind() == CollectAnswer.Kind.NOT_ON_WALL) {
            boolean first = parked.add(mapId);
            if (uploaded) {
                waitUntil(mapId, nowMillis);
            } else if (first) {
                waitUntil(mapId, nowMillis + NOT_ON_WALL_MILLIS);
            }
            return;
        }
        int retry = retries.merge(mapId, 1, Integer::sum);
        long wait = Math.max(RETRY_MILLIS[Math.min(retry, RETRY_MILLIS.length) - 1], answer.retryAfterMillis());
        // Only a busy wall holds the other maps back. One broken map must not.
        if (answer.kind() == CollectAnswer.Kind.TRY_LATER) {
            pausedUntilMillis = Math.max(pausedUntilMillis, nowMillis + wait);
        }
        if (retry > RETRY_MILLIS.length) return;
        waitUntil(mapId, nowMillis + wait);
    }

    /** The wall has this map now, so asking for it too early can be made up for. */
    void onUploaded(int mapId, long nowMillis) {
        if (inFlight.contains(mapId)) {
            uploadedMeanwhile.add(mapId);
        } else if (parked.contains(mapId)) {
            waitUntil(mapId, nowMillis);
        }
    }

    /** The wall refuses every map until the account is linked. Those are asked for again when they are seen again. */
    void onLinked() {
        for (int mapId : refused) forget(mapId);
        refused.clear();
    }

    /** Without room the map is parked, not forgotten: it may still be on screen and would go out again next tick. */
    private void waitUntil(int mapId, long millis) {
        if (waiting.containsKey(mapId) || waiting.size() < MAX_WAITING) {
            waiting.put(mapId, millis);
        } else {
            parked.add(mapId);
        }
    }

    private void forget(int mapId) {
        known.remove(mapId);
        retries.remove(mapId);
    }
}
