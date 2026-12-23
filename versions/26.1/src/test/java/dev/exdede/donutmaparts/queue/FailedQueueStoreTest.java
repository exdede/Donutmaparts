package dev.exdede.donutmaparts.queue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class FailedQueueStoreTest {
    @Test
    void roundTripsItems(@TempDir Path dir) {
        Path file = dir.resolve("failed_queue.json");
        byte[] pixels = new byte[16384];
        pixels[0] = 42;
        MapCapture item = new MapCapture(7, "c".repeat(64), pixels);
        new FailedQueueStore(file).save(List.of(item));
        List<MapCapture> loaded = new FailedQueueStore(file).load();
        assertEquals(1, loaded.size());
        assertEquals(7, loaded.get(0).mapId());
        assertEquals("c".repeat(64), loaded.get(0).hashHex());
        assertEquals(42, loaded.get(0).pixels()[0]);
    }

    @Test
    void loadReturnsEmptyWhenMissingOrCorrupt(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("failed_queue.json");
        assertTrue(new FailedQueueStore(file).load().isEmpty());
        java.nio.file.Files.writeString(file, "not json{{{");
        assertTrue(new FailedQueueStore(file).load().isEmpty());
    }

    private static MapCapture cap(int id) {
        return new MapCapture(id, String.valueOf(id).repeat(64), new byte[16384]);
    }

    private static List<Integer> ids(List<MapCapture> items) {
        return items.stream().map(MapCapture::mapId).sorted().toList();
    }

    @Test
    void carriedItemsStayOnDiskUntilTheyAreUploaded(@TempDir Path dir) {
        FailedQueueStore store = new FailedQueueStore(dir.resolve("failed_queue.json"));
        store.save(List.of(cap(1), cap(2)));
        UploadQueue queue = new UploadQueue(() -> 0L);
        for (MapCapture c : store.load()) queue.enqueue(c);

        // A launch that never gets to upload.
        store.save(queue.unconfirmed());
        assertEquals(List.of(1, 2), ids(store.load()));

        List<MapCapture> batch = queue.takeBatch(1);
        store.save(queue.unconfirmed());
        assertEquals(List.of(1, 2), ids(store.load()));
        queue.onBatchResult(batch, true);
        store.save(queue.unconfirmed());
        assertEquals(List.of(2), ids(store.load()));
    }

    @Test
    void rejoinInTheSameLaunchNeitherLosesNorDoubles(@TempDir Path dir) {
        FailedQueueStore store = new FailedQueueStore(dir.resolve("failed_queue.json"));
        UploadQueue queue = new UploadQueue(() -> 0L);
        queue.enqueue(cap(1));
        List<MapCapture> inFlight = queue.takeBatch(100);
        queue.enqueue(cap(2));
        store.save(queue.unconfirmed());

        // Joined again: a new capture, then the old batch fails, then a second leave.
        queue.enqueue(cap(3));
        queue.onBatchResult(inFlight, false);
        store.save(queue.unconfirmed());
        assertEquals(List.of(1, 2, 3), ids(store.load()));
        store.save(queue.unconfirmed());
        assertEquals(List.of(1, 2, 3), ids(store.load()));
    }

    @Test
    void saveReplacesTheFileAndLeavesNoTemporaryFile(@TempDir Path dir) throws Exception {
        FailedQueueStore store = new FailedQueueStore(dir.resolve("failed_queue.json"));
        store.save(List.of(cap(1), cap(2)));
        store.save(List.of(cap(3)));
        assertEquals(List.of(3), ids(store.load()));
        try (var files = java.nio.file.Files.list(dir)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void failedWriteKeepsTheOldFile(@TempDir Path dir) throws Exception {
        FailedQueueStore store = new FailedQueueStore(dir.resolve("failed_queue.json"));
        store.save(List.of(cap(1)));
        // A directory in the way of the temporary file makes the write fail.
        java.nio.file.Files.createDirectory(dir.resolve("failed_queue.json.tmp"));
        assertThrows(java.io.UncheckedIOException.class, () -> store.save(List.of(cap(2))));
        assertEquals(List.of(1), ids(store.load()));
    }
}
