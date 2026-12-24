package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.capture.CaptureGate;
import dev.exdede.donutmaparts.capture.SettleTracker;
import dev.exdede.donutmaparts.net.BackendClient;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Maps seen while the login to the wall is still running, on the real
 * SessionState. Each test also lets a map through, so none of them can pass
 * just because nothing is ever captured.
 */
class HeldMapsTest {
    private static final long SETTLE = 1_500;

    private final SessionState state = new SessionState();
    private final CaptureGate gate = new CaptureGate(state::current);
    private long now = 1_000_000;

    private int joinDonut() {
        int visit = state.startVisit();
        state.enterDonutSmp();
        state.startLogin(new BackendClient("http://127.0.0.1:1"));
        return visit;
    }

    private void finishLogin(int visit) {
        state.acceptToken(visit, "token");
        state.acceptStatus(visit, false);
    }

    private static byte[] pixels(int color) {
        byte[] out = new byte[16384];
        Arrays.fill(out, (byte) color);
        return out;
    }

    private CaptureGate.Outcome see(int mapId) {
        return gate.onUpdate(true, mapId, pixels(mapId % 100 + 1), now); // never blank
    }

    /** Runs the client ticks of a few seconds and returns every captured map id. */
    private List<Integer> captured() {
        return capturedPromotions().stream().map(SettleTracker.Promotion::mapId).sorted().toList();
    }

    private List<SettleTracker.Promotion> capturedPromotions() {
        List<SettleTracker.Promotion> out = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            out.addAll(gate.tick(true, now, SETTLE));
            now += 50;
        }
        return out;
    }

    @Test
    void mapsSeenDuringTheLoginAreCapturedOnceItIsDone() {
        int visit = joinDonut();
        assertEquals(CaptureGate.Outcome.HELD, see(1));
        assertEquals(CaptureGate.Outcome.HELD, see(2));
        assertEquals(List.of(), captured(), "nothing before the login is done");
        finishLogin(visit);
        assertEquals(List.of(1, 2), captured());
        assertEquals(List.of(), captured(), "only once");
    }

    @Test
    void theLatestPixelsOfAHeldMapWin() {
        int visit = joinDonut();
        gate.onUpdate(true, 1, pixels(10), now);
        gate.onUpdate(true, 1, pixels(11), now);
        gate.onUpdate(true, 2, pixels(20), now);
        finishLogin(visit);
        // Arrives after the login, before the tick that lets the held ones through.
        gate.onUpdate(true, 2, pixels(21), now);
        List<SettleTracker.Promotion> out = capturedPromotions();
        assertEquals(2, out.size());
        for (var p : out) assertArrayEquals(pixels(p.mapId() == 1 ? 11 : 21), p.pixels());
    }

    @Test
    void aHeldMapStillHasToSettle() {
        int visit = joinDonut();
        see(1);
        now += 60_000;
        finishLogin(visit);
        assertTrue(gate.tick(true, now, SETTLE).isEmpty(), "it may still be streaming in");
        assertEquals(List.of(1), captured());
    }

    @Test
    void leavingDuringTheLoginThrowsHeldMapsAway() {
        int first = joinDonut();
        see(1);
        state.startVisit(); // disconnect
        gate.clear();
        assertThrows(IllegalStateException.class, () -> state.acceptToken(first, "late"));
        int second = joinDonut();
        see(2);
        finishLogin(second);
        assertEquals(List.of(2), captured());
    }

    @Test
    void joiningAgainThrowsHeldMapsAwayEvenWithoutADisconnectOrATick() {
        joinDonut();
        see(1);
        int second = joinDonut();
        finishLogin(second);
        see(2);
        assertEquals(List.of(2), captured());
    }

    @Test
    void mapsOfAnotherServerAreNeverHeld() {
        int donut = joinDonut();
        see(1);
        state.startVisit(); // some other server, no login
        assertEquals(CaptureGate.Outcome.IGNORED, see(2));
        assertThrows(IllegalStateException.class, () -> state.acceptStatus(donut, false));
        assertEquals(List.of(), captured());
        int back = joinDonut();
        see(3);
        finishLogin(back);
        assertEquals(List.of(3), captured());
    }

    @Test
    void aRefusedLoginThrowsHeldMapsAway() {
        int first = joinDonut();
        see(1);
        state.loginFailed(first);
        assertEquals(CaptureGate.Outcome.IGNORED, see(2));
        assertEquals(List.of(), captured());

        int restricted = joinDonut();
        see(3);
        state.acceptToken(restricted, "token");
        state.acceptStatus(restricted, true);
        assertEquals(List.of(), captured());

        int third = joinDonut();
        see(4);
        finishLogin(third);
        assertEquals(List.of(4), captured());
    }

    @Test
    void switchingCapturingOffThrowsEverythingAway() {
        int visit = joinDonut();
        see(1);
        gate.tick(false, now, SETTLE);
        assertEquals(CaptureGate.Outcome.IGNORED, gate.onUpdate(false, 2, pixels(2), now));
        see(3); // switched on again
        finishLogin(visit);
        assertEquals(List.of(3), captured());

        see(4);
        gate.tick(false, now, SETTLE); // off while it settles
        assertEquals(List.of(), captured());
    }

    @Test
    void theNumberOfHeldMapsIsBounded() {
        int visit = joinDonut();
        see(1);
        for (int i = 2; i <= CaptureGate.MAX_HELD; i++) see(i);
        see(1); // seen again, so 2 is now the oldest
        see(100_001);
        finishLogin(visit);
        List<Integer> out = captured();
        assertEquals(CaptureGate.MAX_HELD, out.size());
        assertTrue(out.contains(1));
        assertTrue(out.contains(100_001));
        assertFalse(out.contains(2));
    }
}
