package dev.exdede.donutmaparts.session;

import dev.exdede.donutmaparts.net.BackendClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionStateTest {
    private final SessionState state = new SessionState();

    private int joinDonut() {
        int visit = state.startVisit();
        state.enterDonutSmp();
        state.startLogin(new BackendClient("http://127.0.0.1:1"));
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
    void theVisitTellsHowFarTheLoginGot() {
        assertEquals(Visit.Login.NONE, state.current().login());
        int first = joinDonut();
        assertEquals(new Visit(first, Visit.Login.RUNNING), state.current());
        state.acceptToken(first, "token");
        assertEquals(Visit.Login.RUNNING, state.current().login(), "not done before the status answer");
        state.acceptStatus(first, false);
        assertEquals(new Visit(first, Visit.Login.DONE), state.current());

        int second = joinDonut();
        state.loginFailed(first);
        assertEquals(new Visit(second, Visit.Login.RUNNING), state.current(), "a late failure is not this login's");
        state.loginFailed(second);
        assertEquals(new Visit(second, Visit.Login.NONE), state.current());

        int third = joinDonut();
        state.acceptToken(third, "token");
        state.acceptStatus(third, true);
        assertEquals(new Visit(third, Visit.Login.NONE), state.current(), "restricted");
    }

    @Test
    void uploadsOnlyHaveATargetWhileTheSessionIsActiveAndCapturingIsOn() {
        int visit = joinDonut();
        assertNull(state.uploadTarget(true, "Paper"));
        state.acceptToken(visit, "token");
        state.acceptStatus(visit, false);
        assertEquals("token", state.uploadTarget(true, "Paper").token());
        assertEquals("Paper", state.uploadTarget(true, "Paper").brandHint());
        assertNull(state.uploadTarget(false, "Paper"), "capturing switched off");
        state.startVisit();
        assertNull(state.uploadTarget(true, "Paper"), "left the server");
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
