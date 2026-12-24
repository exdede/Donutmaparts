package dev.exdede.donutmaparts.queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QueueSaverTest {
    @TempDir Path dir;
    long now = 1_000_000;
    /** Handed to the background, not run yet. */
    final List<Runnable> background = new ArrayList<>();
    final List<RuntimeException> errors = new ArrayList<>();
    UploadQueue queue;
    FailedQueueStore store;
    QueueSaver saver;

    @BeforeEach
    void setup() {
        queue = new UploadQueue(() -> now);
        store = new FailedQueueStore(dir.resolve("failed_queue.json"));
        saver = new QueueSaver(queue, store, background::add, () -> now, errors::add);
    }

    private void runBackground() {
        List<Runnable> tasks = List.copyOf(background);
        background.clear();
        tasks.forEach(Runnable::run);
    }

    private List<Integer> onDisk() {
        return store.load().stream().map(MapCapture::mapId).sorted().toList();
    }

    /** One call every second, as the client tick does. Returns how many saves were started. */
    private int savesWithin(int seconds) {
        int saves = 0;
        for (int i = 0; i < seconds; i++) {
            saver.saveIfDue();
            saves += background.size();
            runBackground();
            now += 1_000;
        }
        return saves;
    }

    @Test
    void aQueuedMapIsSavedWithoutWaitingForAnUpload() {
        queue.enqueue(UploadQueueTest.cap(1));
        saver.saveIfDue();
        assertEquals(List.of(), onDisk(), "not written on the calling thread");
        runBackground();
        assertEquals(List.of(1), onDisk());
    }

    @Test
    void savesAreSpacedOutAndTheLastChangeIsNotForgotten() {
        for (int id = 1; id <= 20; id++) {
            queue.enqueue(UploadQueueTest.cap(id));
            assertTrue(savesWithin(1) <= 1);
        }
        assertEquals(List.of(1), onDisk());
        assertEquals(1, savesWithin(60));
        assertEquals(20, onDisk().size());
        assertEquals(0, savesWithin(600), "nothing changed, nothing to write");
    }

    @Test
    void uploadedMapsLeaveTheFileAndRefusedOnesStay() {
        for (int id = 1; id <= 3; id++) queue.enqueue(UploadQueueTest.cap(id));
        saver.saveNow();
        queue.onBatchResult(queue.takeBatch(1), true);
        queue.onRefused(queue.takeBatch(1));
        saver.saveNow();
        assertEquals(List.of(2, 3), onDisk());
    }

    @Test
    void aFailedSaveIsReportedAndTriedAgain() throws Exception {
        queue.enqueue(UploadQueueTest.cap(1));
        Path inTheWay = Files.createDirectory(dir.resolve("failed_queue.json.tmp"));
        assertEquals(1, savesWithin(10));
        assertEquals(1, errors.size());
        Files.delete(inTheWay);
        assertEquals(1, savesWithin(60));
        assertEquals(List.of(1), onDisk());
    }

    @Test
    void savesFromSeveralThreadsEndWithTheNewestMaps() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        for (int id = 1; id <= 40; id++) {
            queue.enqueue(UploadQueueTest.cap(id));
            pool.execute(saver::saveNow);
        }
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertEquals(List.of(), errors);
        assertEquals(40, onDisk().size());
    }
}
