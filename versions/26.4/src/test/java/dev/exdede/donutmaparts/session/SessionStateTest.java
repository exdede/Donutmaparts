package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.net.BackendClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionStateTest {
    private final SessionState state = new SessionState();

    private int joinDonut() {
        int visit = state.startVisit();
        state.enterDonutSmp();
        state.useClient(new BackendClient("http://127.0.0.1:1"));
        return visit;
    }

    @Test
    void answersForTheCurrentServerStartTheSession() {
        int visit = joinDonut();
        assertFalse(state.isActive());
        state.acceptToken(visit, "token");
        assertFalse(state.isActive(), "not before the status answer");
        state.acceptStatus(visit, false);
        assertTrue(state.isActive());
        assertTrue(state.isOnDonutSmp());
        assertEquals("token", state.token());
        assertNotNull(state.client());
    }

    @Test
    void aRestrictedAccountStaysInactive() {
        int visit = joinDonut();
        state.acceptToken(visit, "token");
        state.acceptStatus(visit, true);
        assertFalse(state.isActive());
        assertTrue(state.isRestricted());
    }

    @Test
    void aHandshakeThatFinishesOnAnotherServerDoesNotStartCapturingThere() {
        int donut = joinDonut();
        state.startVisit(); // disconnect
        state.startVisit(); // joined some other server
        assertThrows(IllegalStateException.class, () -> state.acceptToken(donut, "token"));
        assertThrows(IllegalStateException.class, () -> state.acceptStatus(donut, false));
        assertFalse(state.isActive());
        assertNull(state.token());
        assertNull(state.client());
        assertFalse(state.isOnDonutSmp());
    }

    @Test
    void aStatusAnswerThatComesAfterLeavingIsDropped() {
        int visit = joinDonut();
        state.acceptToken(visit, "token");
        state.startVisit();
        assertThrows(IllegalStateException.class, () -> state.acceptStatus(visit, false));
        assertFalse(state.isActive());
        assertFalse(state.isCurrent(visit));
    }

    @Test
    void aLateAnswerFromTheFirstJoinDoesNotTouchTheSecond() {
        int first = joinDonut();
        int second = joinDonut();
        state.acceptToken(second, "new");
        state.acceptStatus(second, false);
        assertThrows(IllegalStateException.class, () -> state.acceptToken(first, "old"));
        assertThrows(IllegalStateException.class, () -> state.acceptStatus(first, true));
        assertEquals("new", state.token());
        assertTrue(state.isActive());
    }
}
