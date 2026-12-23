package dev.exdede.donutmaparts.tracking;

import dev.exdede.donutmaparts.net.BackendClient.CollectAnswer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Which maps auto-collection already sent, and which ones the wall was too
 * busy for and get another try. Client thread only. Pure, no Minecraft
 * imports, unit tested.
 *
 * In-memory only, cleared on relaunch. The backend endpoint is idempotent
 * (INSERT OR IGNORE), so this only has to stop the same request from going out
 * every tick while one container stays open.
 */
final class AutoCollectLog {
    /** Wait before each further try. After the last one the map is left alone until a relaunch. */
    static final long[] RETRY_MILLIS = {10_000, 30_000, 120_000, 300_000};
    static final int MAX_WAITING = 500;
    /** Waiting maps go out one by one, so a full auction page does not hit a busy wall all at once. */
    static final long GAP_MILLIS = 500;

    private final Set<Integer> known = new HashSet<>();
    private final Map<Integer, Integer> retries = new HashMap<>();
    /** Map id to the earliest time for its next try. */
    private final Map<Integer, Long> waiting = new LinkedHashMap<>();
    private long pausedUntilMillis;
    private long lastRetryMillis;
    private int visit;
    private boolean allowed;

    /**
     * Called every tick. Maps still waiting when the player leaves the server
     * or switches the feature off are dropped, and count as never seen.
     */
    void sync(int visitNumber, boolean collectingAllowed) {
        if (visitNumber != visit || !collectingAllowed) {
            for (int mapId : waiting.keySet()) forget(mapId);
            waiting.clear();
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
            return entry.getKey();
        }
        return null;
    }

    /** visitNumber is the visit the request was sent in. */
    void onAnswer(int visitNumber, int mapId, CollectAnswer answer, long nowMillis) {
        if (answer.kind() != CollectAnswer.Kind.TRY_LATER) {
            retries.remove(mapId);
            return;
        }
        if (visitNumber != visit || !allowed) {
            forget(mapId);
            return;
        }
        int retry = retries.merge(mapId, 1, Integer::sum);
        long wait = Math.max(RETRY_MILLIS[Math.min(retry, RETRY_MILLIS.length) - 1], answer.retryAfterMillis());
        pausedUntilMillis = Math.max(pausedUntilMillis, nowMillis + wait);
        if (retry > RETRY_MILLIS.length) return;
        if (waiting.size() < MAX_WAITING) {
            waiting.put(mapId, nowMillis + wait);
        } else {
            forget(mapId);
        }
    }

    private void forget(int mapId) {
        known.remove(mapId);
        retries.remove(mapId);
    }
}
