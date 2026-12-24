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

    /** One entry exactly as 0.6.0 wrote it. */
    private static String entry060(int id) {
        return new com.google.gson.Gson().toJson(java.util.Map.of("mapId", id, "hash", "a".repeat(64),
            "pixelsBase64", java.util.Base64.getEncoder().encodeToString(new byte[16384])));
    }

    private static List<String> names(Path dir) throws Exception {
        try (var files = java.nio.file.Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void aFileFrom060StillLoads(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("failed_queue.json");
        java.nio.file.Files.writeString(file, "[" + entry060(1) + "," + entry060(-2) + "]");
        assertEquals(List.of(-2, 1), ids(new FailedQueueStore(file).load()));
        assertEquals(List.of("failed_queue.json"), names(dir));
    }

    @Test
    void brokenEntriesAreSkippedAndTheRestLoads(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("failed_queue.json");
        String fewPixels = "{\"mapId\":5,\"hash\":\"" + "a".repeat(64) + "\",\"pixelsBase64\":\"AAAA\"}";
        java.nio.file.Files.writeString(file, "[" + entry060(1) + ",null,7,{},{\"mapId\":4},"
            + fewPixels + "," + entry060(2).replace("AAAA", "!!!!") + "," + entry060(3) + "]");
        assertEquals(List.of(1, 3), ids(new FailedQueueStore(file).load()));
    }

    @Test
    void anUnreadableFileIsKeptAside(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("failed_queue.json");
        String cutOff = "[" + entry060(1) + "," + entry060(2).substring(0, 500);
        java.nio.file.Files.writeString(file, cutOff);
        FailedQueueStore store = new FailedQueueStore(file);
        assertTrue(store.load().isEmpty());
        store.save(List.of(cap(3)));
        assertEquals(List.of(3), ids(store.load()));
        List<String> names = names(dir);
        assertEquals(2, names.size(), names.toString());
        assertEquals(cutOff, java.nio.file.Files.readString(dir.resolve(names.get(1))));
    }
}
