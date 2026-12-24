package dev.exdede.donutmaparts.capture;

import dev.exdede.donutmaparts.session.Visit;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Decides whether a map update may be captured. Once the login to the wall is
 * done it goes on to SettleTracker. While the login is still running it is
 * held here, and it only ever gets out if that same login succeeds: leaving,
 * joining anywhere else, a refused login and switching capturing off all throw
 * it away. Pure, no Minecraft imports, unit tested.
 *
 * Leaving can be reported from another thread than the client one. The session
 * is read under this lock, and the leave ends the visit before it calls clear(),
 * so nothing from the old server is left behind either way.
 */
public final class CaptureGate {
    public enum Outcome { IGNORED, HELD, SETTLING }

    /** 16 KB each, so 8 MB at most. The map seen longest ago makes room. */
    public static final int MAX_HELD = 512;

    private final Supplier<Visit> session;
    private final SettleTracker settling = new SettleTracker();
    private final Map<Integer, byte[]> held = new LinkedHashMap<>();
    private int heldVisit;

    public CaptureGate(Supplier<Visit> session) {
        this.session = session;
    }

    public synchronized Outcome onUpdate(boolean captureEnabled, int mapId, byte[] pixels, long nowMillis) {
        if (!captureEnabled) {
            clear();
            return Outcome.IGNORED;
        }
        Visit visit = session.get();
        dropHeldUnlessFor(visit);
        // Whatever is held for this map is older than these pixels.
        held.remove(mapId);
        return switch (visit.login()) {
            case NONE -> Outcome.IGNORED;
            case RUNNING -> {
                if (held.size() >= MAX_HELD) {
                    Iterator<Integer> oldest = held.keySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
                held.put(mapId, pixels.clone());
                yield Outcome.HELD;
            }
            case DONE -> {
                settling.observe(mapId, pixels, nowMillis);
                yield Outcome.SETTLING;
            }
        };
    }

    /** Lets held maps through once their login is done, and returns every map that has settled. */
    public synchronized List<SettleTracker.Promotion> tick(boolean captureEnabled, long nowMillis,
                                                           long settleDelayMillis) {
        if (!captureEnabled) {
            clear();
            return List.of();
        }
        Visit visit = session.get();
        dropHeldUnlessFor(visit);
        if (visit.login() == Visit.Login.DONE && !held.isEmpty()) {
            held.forEach((mapId, pixels) -> settling.observe(mapId, pixels, nowMillis));
            held.clear();
        }
        return settling.collectSettled(nowMillis, settleDelayMillis);
    }

    public synchronized void clear() {
        held.clear();
        settling.clear();
    }

    synchronized int heldCount() {
        return held.size();
    }

    private void dropHeldUnlessFor(Visit visit) {
        if (visit.number() != heldVisit || visit.login() == Visit.Login.NONE) held.clear();
        heldVisit = visit.number();
    }
}
