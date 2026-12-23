package dev.exdede.donutmaparts.tracking;

import dev.exdede.donutmaparts.net.BackendClient.CollectAnswer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AutoCollectLogTest {
    private static final CollectAnswer ADDED = new CollectAnswer(CollectAnswer.Kind.ADDED, 0);
    private static final CollectAnswer REFUSED = new CollectAnswer(CollectAnswer.Kind.REFUSED, 0);
    private static final CollectAnswer BUSY = new CollectAnswer(CollectAnswer.Kind.TRY_LATER, 0);

    private final AutoCollectLog log = new AutoCollectLog();
    private long now = 1_000_000;

    @BeforeEach
    void join() {
        log.sync(1, true);
    }

    /** What goes out over the given time, one tick every 50 ms. */
    private List<Integer> sentWithin(long millis) {
        List<Integer> out = new ArrayList<>();
        for (long end = now + millis; now < end; now += 50) {
            Integer id = log.nextRetry(now);
            if (id != null) out.add(id);
        }
        return out;
    }

    @Test
    void aBusyWallIsAskedAgainFourTimesAndThenLeftAlone() {
        assertTrue(log.claim(1, now));
        for (long wait : AutoCollectLog.RETRY_MILLIS) {
            log.onAnswer(1, 1, BUSY, now);
            assertEquals(List.of(), sentWithin(wait));
            assertEquals(List.of(1), sentWithin(50));
        }
        log.onAnswer(1, 1, BUSY, now);
        assertEquals(List.of(), sentWithin(3_600_000));
        assertTrue(log.knows(1), "not sent again on sight either");
    }

    @Test
    void theWallsOwnWaitingTimeIsRespected() {
        assertTrue(log.claim(1, now));
        log.onAnswer(1, 1, new CollectAnswer(CollectAnswer.Kind.TRY_LATER, 60_000), now);
        assertEquals(List.of(), sentWithin(60_000));
        assertEquals(List.of(1), sentWithin(1_000));
    }

    @Test
    void aRealRefusalOrASuccessIsFinal() {
        for (int id = 1; id <= 3; id++) assertTrue(log.claim(id, now));
        log.onAnswer(1, 1, REFUSED, now);
        log.onAnswer(1, 2, ADDED, now);
        log.onAnswer(1, 3, BUSY, now);
        assertEquals(List.of(3), sentWithin(3_600_000));
        assertTrue(log.knows(1));
        assertTrue(log.knows(2));
    }

    @Test
    void newMapsWaitWhileTheWallIsBusyAndThenGoOutOneByOne() {
        assertTrue(log.claim(1, now));
        log.onAnswer(1, 1, BUSY, now);
        for (int id = 2; id <= 45; id++) assertFalse(log.claim(id, now));
        assertEquals(List.of(), sentWithin(10_000));
        assertTrue(sentWithin(5_000).size() <= 10);
        assertEquals(35, sentWithin(60_000).size());
    }

    @Test
    void leavingTheServerDropsWaitingMaps() {
        assertTrue(log.claim(1, now));
        assertTrue(log.claim(2, now));
        log.onAnswer(1, 1, BUSY, now);
        log.sync(2, false); // another server
        log.onAnswer(1, 2, BUSY, now); // answered too late
        assertEquals(List.of(), sentWithin(3_600_000));
        log.sync(3, true); // back on DonutSMP
        assertEquals(List.of(), sentWithin(3_600_000));
        assertFalse(log.knows(1), "sent again only when it is seen again");
        assertFalse(log.knows(2));
        assertTrue(log.claim(1, now));
    }

    @Test
    void switchingItOffDropsWaitingMaps() {
        assertTrue(log.claim(1, now));
        assertTrue(log.claim(2, now));
        log.onAnswer(1, 1, BUSY, now);
        log.sync(1, false);
        log.onAnswer(1, 2, BUSY, now);
        log.sync(1, true);
        assertEquals(List.of(), sentWithin(3_600_000));
        assertFalse(log.knows(1));
        assertFalse(log.knows(2));
    }

    @Test
    void theNumberOfWaitingMapsIsBounded() {
        assertTrue(log.claim(0, now));
        log.onAnswer(1, 0, BUSY, now);
        for (int id = 1; id <= AutoCollectLog.MAX_WAITING + 10; id++) log.claim(id, now);
        assertTrue(log.knows(AutoCollectLog.MAX_WAITING - 1));
        assertFalse(log.knows(AutoCollectLog.MAX_WAITING), "seen again later instead");
        assertEquals(AutoCollectLog.MAX_WAITING, sentWithin(3_600_000).size());
    }
}
