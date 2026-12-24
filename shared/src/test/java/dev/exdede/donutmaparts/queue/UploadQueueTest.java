package dev.exdede.donutmaparts.queue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class UploadQueueTest {
    long now;
    UploadQueue queue;

    @BeforeEach
    void setup() {
        now = 1_000_000L;
        queue = new UploadQueue(() -> now);
    }

    static MapCapture cap(int id) {
        return new MapCapture(id, String.valueOf(id).repeat(1).concat("f".repeat(63)).substring(0, 64), new byte[16384]);
    }

    /** Sorted, so a doubled or missing map shows up whatever pool it is in. */
    List<Integer> unconfirmedIds() {
        return queue.unconfirmed().stream().map(MapCapture::mapId).sorted().toList();
    }

    @Test
    void enqueueSetsQueuedStateAndPosition() {
        queue.enqueue(cap(1));
        queue.enqueue(cap(2));
        assertEquals(CaptureState.QUEUED, queue.stateOf(1));
        assertEquals(1, queue.queuePositionOf(1));
        assertEquals(2, queue.queuePositionOf(2));
        assertEquals(2, queue.pendingCount());
    }

    @Test
    void flushTriggersOnMinItemsOrInterval() {
        assertFalse(queue.shouldFlush(10, 30_000));
        for (int i = 0; i < 10; i++) queue.enqueue(cap(i));
        assertTrue(queue.shouldFlush(10, 30_000));

        UploadQueue q2 = new UploadQueue(() -> now);
        q2.enqueue(cap(99));
        assertFalse(q2.shouldFlush(10, 30_000));
        now += 30_001;
        assertTrue(q2.shouldFlush(10, 30_000));
    }

    @Test
    void takeBatchMarksUploadingAndCapsSize() {
        for (int i = 0; i < 150; i++) queue.enqueue(cap(i));
        List<MapCapture> batch = queue.takeBatch(100);
        assertEquals(100, batch.size());
        assertEquals(CaptureState.UPLOADING, queue.stateOf(0));
        assertEquals(CaptureState.QUEUED, queue.stateOf(120));
    }

    @Test
    void transportSuccessMarksUploaded() {
        queue.enqueue(cap(1));
        List<MapCapture> batch = queue.takeBatch(100);
        queue.onBatchResult(batch, true);
        assertEquals(CaptureState.UPLOADED, queue.stateOf(1));
        assertEquals(0, queue.pendingCount());
    }

    @Test
    void transportFailureBacksOffThenFails() {
        queue.enqueue(cap(1));
        for (long expectedDelay : new long[]{10_000, 30_000, 120_000, 300_000}) {
            List<MapCapture> batch = queue.takeBatch(100);
            assertEquals(1, batch.size());
            queue.onBatchResult(batch, false);
            assertEquals(CaptureState.RETRY, queue.stateOf(1));
            assertTrue(queue.takeBatch(100).isEmpty(), "not retryable before backoff elapses");
            now += expectedDelay + 1;
        }
        List<MapCapture> batch = queue.takeBatch(100);
        queue.onBatchResult(batch, false);
        assertEquals(CaptureState.FAILED, queue.stateOf(1));
        assertEquals(List.of(1), unconfirmedIds());
        assertEquals(0, queue.pendingCount());
    }

    @Test
    void unconfirmedCoversEveryPoolAndRemovesNothing() {
        queue.enqueue(cap(1));
        for (int i = 0; i <= UploadQueue.BACKOFF_MILLIS.length; i++) {
            queue.onBatchResult(queue.takeBatch(100), false);
            now += 300_001;
        }
        queue.enqueue(cap(2));
        List<MapCapture> second = queue.takeBatch(100);
        queue.enqueue(cap(3));
        List<MapCapture> third = queue.takeBatch(100);
        queue.onBatchResult(second, false);
        queue.enqueue(cap(4));
        assertEquals(CaptureState.FAILED, queue.stateOf(1));
        assertEquals(CaptureState.RETRY, queue.stateOf(2));
        assertEquals(CaptureState.UPLOADING, queue.stateOf(3));
        assertEquals(CaptureState.QUEUED, queue.stateOf(4));

        assertEquals(List.of(1, 2, 3, 4), unconfirmedIds());
        assertEquals(List.of(1, 2, 3, 4), unconfirmedIds());
        assertEquals(2, queue.pendingCount());
        queue.onBatchResult(third, true);
        assertEquals(List.of(1, 2, 4), unconfirmedIds());
    }

    @Test
    void partialResultsKeepTheRestInFlight() {
        for (int i = 1; i <= 4; i++) queue.enqueue(cap(i));
        List<MapCapture> batch = queue.takeBatch(100);
        queue.onBatchResult(List.copyOf(batch.subList(0, 2)), true);
        assertEquals(List.of(3, 4), unconfirmedIds());
        queue.onBatchResult(List.copyOf(batch.subList(2, 3)), false);
        assertEquals(List.of(3, 4), unconfirmedIds());
        queue.onBatchResult(List.copyOf(batch.subList(3, 4)), true);
        assertEquals(List.of(3), unconfirmedIds());
    }

    @Test
    void resultAfterSnapshotLeavesTheSnapshotAlone() {
        queue.enqueue(cap(1));
        queue.enqueue(cap(2));
        List<MapCapture> batch = queue.takeBatch(100);
        List<MapCapture> snapshot = queue.unconfirmed();
        queue.onBatchResult(batch, true);
        assertEquals(2, snapshot.size());
        assertTrue(queue.unconfirmed().isEmpty());
    }

    @Test
    void secondResultForTheSameBatchIsIgnored() {
        queue.enqueue(cap(1));
        List<MapCapture> batch = queue.takeBatch(100);
        queue.onBatchResult(batch, true);
        queue.onBatchResult(batch, false);
        assertEquals(CaptureState.UPLOADED, queue.stateOf(1));
        assertTrue(queue.unconfirmed().isEmpty());
        assertEquals(0, queue.pendingCount());
    }

    @Test
    void tryLaterHoldsBackNewMapsTooForAsLongAsTheWallAsked() {
        queue.enqueue(cap(1));
        queue.onTryLater(queue.takeBatch(100), 60_000);
        queue.enqueue(cap(2));
        assertEquals(CaptureState.RETRY, queue.stateOf(1));
        now += 59_999;
        assertFalse(queue.shouldFlush(1, 0));
        assertTrue(queue.takeBatch(100).isEmpty());
        now += 1;
        assertTrue(queue.shouldFlush(1, 0));
        assertEquals(2, queue.takeBatch(100).size());
    }

    @Test
    void tryLaterNeverGivesUpOnAMap() {
        queue.enqueue(cap(1));
        for (int i = 0; i < 50; i++) {
            List<MapCapture> batch = queue.takeBatch(100);
            assertEquals(1, batch.size());
            queue.onTryLater(batch, 0);
            assertEquals(List.of(1), unconfirmedIds());
            // Without a time from the wall the pause grows to five minutes.
            long pause = UploadQueue.BACKOFF_MILLIS[Math.min(i, 3)];
            now += pause - 1;
            assertTrue(queue.takeBatch(100).isEmpty());
            now += 1;
        }
        queue.onBatchResult(queue.takeBatch(100), true);
        assertEquals(CaptureState.UPLOADED, queue.stateOf(1));
        queue.enqueue(cap(2));
        queue.onTryLater(queue.takeBatch(100), 0);
        now += 10_000;
        assertEquals(1, queue.takeBatch(100).size(), "a success starts the backoff over");
    }

    @Test
    void severalRefusedBatchesAtOnceAreOnePause() {
        queue.enqueue(cap(1));
        List<MapCapture> first = queue.takeBatch(100);
        queue.enqueue(cap(2));
        List<MapCapture> second = queue.takeBatch(100);
        queue.onTryLater(first, 5_000);
        queue.onTryLater(second, 5_000);
        queue.enqueue(cap(3));
        now += 9_999;
        assertTrue(queue.takeBatch(100).isEmpty());
        now += 1;
        assertEquals(3, queue.takeBatch(100).size());
    }

    @Test
    void failedCapturesAreNotRetriedInTheSameLaunch() {
        queue.enqueue(cap(1));
        for (int i = 0; i <= UploadQueue.BACKOFF_MILLIS.length; i++) {
            queue.onBatchResult(queue.takeBatch(100), false);
            now += 300_001;
        }
        assertEquals(List.of(1), unconfirmedIds());
        assertFalse(queue.shouldFlush(1, 0));
        assertTrue(queue.takeBatch(100).isEmpty());
    }

    @Test
    void whenFullTheMapWaitingLongestMakesRoom() {
        queue.enqueue(cap(1));
        queue.onBatchResult(queue.takeBatch(1), false); // tried once, so it is in the retry pool
        queue.enqueue(cap(2));
        List<MapCapture> beingSent = queue.takeBatch(1);
        for (int id = 3; id <= UploadQueue.MAX_UNSENT; id++) queue.enqueue(cap(id));
        assertEquals(UploadQueue.MAX_UNSENT, queue.unconfirmed().size());

        queue.enqueue(cap(10_001));
        assertEquals(UploadQueue.MAX_UNSENT, queue.unconfirmed().size());
        assertNull(queue.stateOf(1), "captured again when it is seen again");
        queue.enqueue(cap(10_002));
        assertNull(queue.stateOf(3));
        assertEquals(CaptureState.UPLOADING, queue.stateOf(2), "never one that is being sent");
        assertEquals(CaptureState.QUEUED, queue.stateOf(10_002));
        queue.onBatchResult(beingSent, true);
        assertEquals(UploadQueue.MAX_UNSENT - 1, queue.unconfirmed().size());
    }

    @Test
    void aRefusedMapIsKeptButNotSentAgain() {
        queue.enqueue(cap(1));
        queue.onRefused(queue.takeBatch(100));
        assertEquals(CaptureState.FAILED, queue.stateOf(1));
        assertEquals(1, queue.unconfirmed().size());
        now += 3_600_000;
        assertTrue(queue.takeBatch(100).isEmpty());
    }
}
