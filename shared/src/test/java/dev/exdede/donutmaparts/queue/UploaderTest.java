package dev.exdede.donutmaparts.queue;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.exdede.donutmaparts.cache.SentHashCache;
import dev.exdede.donutmaparts.net.BackendClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

class UploaderTest {
    @TempDir Path dir;
    HttpServer server;
    volatile long now = 1_000_000;
    volatile int status = 200;
    volatile String retryAfter;
    volatile IntFunction<String> answerFor = id -> "uploaded";
    /** The map ids of every request, in order. */
    final List<List<Integer>> requests = Collections.synchronizedList(new ArrayList<>());
    final Semaphore filed = new Semaphore(0);
    /** Every map id reported as being on the wall now. */
    final List<Integer> onWall = Collections.synchronizedList(new ArrayList<>());
    volatile Uploader.Target target;
    UploadQueue queue;
    SentHashCache cache;
    Uploader uploader;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/mod/upload-batch", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            List<Integer> ids = new ArrayList<>();
            List<String> results = new ArrayList<>();
            for (var el : JsonParser.parseString(body).getAsJsonObject().getAsJsonArray("items")) {
                int id = el.getAsJsonObject().get("minecraft_map_id").getAsInt();
                ids.add(id);
                results.add("{\"minecraft_map_id\":" + id + ",\"status\":\"" + answerFor.apply(id) + "\"}");
            }
            requests.add(ids);
            if (retryAfter != null) ex.getResponseHeaders().set("Retry-After", retryAfter);
            byte[] out = ("{\"results\":[" + String.join(",", results) + "]}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        queue = new UploadQueue(() -> now);
        cache = new SentHashCache(dir.resolve("sent.txt"));
        target = new Uploader.Target(
            new BackendClient("http://127.0.0.1:" + server.getAddress().getPort()), "c".repeat(64), "Paper");
        uploader = new Uploader(queue, cache, () -> target, n -> { }, onWall::add, filed::release, m -> { });
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    void flushAndWait() throws Exception {
        uploader.flushIfDue(1, 0);
        assertTrue(filed.tryAcquire(10, TimeUnit.SECONDS), "no answer was filed");
    }

    void refusedThenTaken(int refusal) throws Exception {
        status = refusal;
        retryAfter = "600";
        queue.enqueue(UploadQueueTest.cap(1));
        flushAndWait();
        queue.enqueue(UploadQueueTest.cap(2));
        for (int second = 0; second < 599; second++) {
            now += 1_000;
            uploader.flushIfDue(1, 0);
        }
        assertEquals(1, requests.size(), "one request, then quiet until the wall's time is up");
        assertEquals(2, queue.unconfirmed().size());

        status = 200;
        retryAfter = null;
        now += 1_000;
        flushAndWait();
        assertEquals(List.of(1, 2), requests.get(1));
        assertTrue(queue.unconfirmed().isEmpty());
        assertTrue(cache.contains(UploadQueueTest.cap(1).hashHex(), 1));
    }

    @Test
    void aCacheFileThatCannotBeWrittenDoesNotCutTheAnswerShort() throws Exception {
        cache = new SentHashCache(Files.createDirectory(dir.resolve("blocked")));
        List<Integer> counted = Collections.synchronizedList(new ArrayList<>());
        uploader = new Uploader(queue, cache, () -> target, counted::add, onWall::add, filed::release, m -> { });
        for (int id = 1; id <= 3; id++) queue.enqueue(UploadQueueTest.cap(id));
        flushAndWait();
        assertEquals(List.of(1, 2, 3), onWall, "auto collect hears about every one of them");
        assertEquals(List.of(3), counted);
    }

    @Test
    void uploadsOffKeepsEveryMapAndWaits() throws Exception {
        refusedThenTaken(503);
    }

    @Test
    void tooFastKeepsEveryMapAndWaits() throws Exception {
        refusedThenTaken(429);
    }

    /** Asks again after the longest wait, far more often than a map may fail. */
    void keepsTryingUntilTheWallIsBack() throws Exception {
        queue.enqueue(UploadQueueTest.cap(1));
        for (int attempt = 0; attempt < 12; attempt++) {
            flushAndWait();
            assertEquals(CaptureState.RETRY, queue.stateOf(1));
            now += 300_000;
        }
    }

    @Test
    void aWallThatIsDownIsAskedUntilItIsBack() throws Exception {
        for (int down : new int[] {502, 504, 522}) {
            status = down;
            keepsTryingUntilTheWallIsBack();
            status = 200;
            flushAndWait();
            assertTrue(queue.unconfirmed().isEmpty(), "sent once the wall was back from " + down);
        }
        assertEquals(39, requests.size());
    }

    @Test
    void noConnectionIsTriedUntilThereIsOne() throws Exception {
        int port = server.getAddress().getPort();
        server.stop(0);
        keepsTryingUntilTheWallIsBack();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/api/mod/upload-batch", ex -> {
            byte[] out = "{\"results\":[{\"minecraft_map_id\":1,\"status\":\"uploaded\"}]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        flushAndWait();
        assertTrue(queue.unconfirmed().isEmpty());
    }

    @Test
    void aMapTheWallBreaksOnStillStopsAfterFiveTries() throws Exception {
        status = 500;
        queue.enqueue(UploadQueueTest.cap(1));
        for (int attempt = 0; attempt < 5; attempt++) {
            flushAndWait();
            now += 300_000;
        }
        assertEquals(CaptureState.FAILED, queue.stateOf(1));
        uploader.flushIfDue(1, 0);
        assertEquals(5, requests.size());
        assertEquals(1, queue.unconfirmed().size(), "kept for the next launch");
    }

    @Test
    void todaysPerMapAnswersAreFiledAsBefore() throws Exception {
        answerFor = id -> id == 1 ? "uploaded" : id == 2 ? "duplicate" : id == 3 ? "banned_content" : "rejected";
        for (int id = 1; id <= 4; id++) queue.enqueue(UploadQueueTest.cap(id));
        flushAndWait();
        assertEquals(CaptureState.UPLOADED, queue.stateOf(1));
        assertEquals(CaptureState.DUPLICATE, queue.stateOf(2));
        assertEquals(CaptureState.BANNED, queue.stateOf(3));
        assertTrue(cache.contains(UploadQueueTest.cap(3).hashHex(), 3));
        assertEquals(List.of(1, 2), onWall);
        assertFalse(cache.contains(UploadQueueTest.cap(4).hashHex(), 4), "a rejected map was not sent");
        assertTrue(queue.unconfirmed().isEmpty());
        now += 3_600_000;
        uploader.flushIfDue(1, 0);
        assertEquals(1, requests.size(), "a real refusal is not repeated");
    }

    @Test
    void nothingIsSentWithoutATarget() throws Exception {
        queue.enqueue(UploadQueueTest.cap(1));
        Uploader.Target on = target;
        target = null; // left the server, or capturing switched off
        uploader.flushIfDue(1, 0);
        assertEquals(CaptureState.QUEUED, queue.stateOf(1));
        target = on;
        flushAndWait();
        assertEquals(List.of(List.of(1)), requests);
    }

    @Test
    void mapsTheWallCallsABadRequestAreKeptForTheNextLaunch() throws Exception {
        status = 400;
        for (int id = 1; id <= 2; id++) queue.enqueue(UploadQueueTest.cap(id));
        uploader.flushIfDue(1, 0);
        assertTrue(filed.tryAcquire(2, 10, TimeUnit.SECONDS), "both halves are filed");
        assertEquals(3, requests.size(), "together, then one by one");
        assertEquals(2, queue.unconfirmed().size(), "a broken wall must not cost the maps");
        now += 3_600_000;
        uploader.flushIfDue(1, 0);
        assertEquals(3, requests.size(), "not sent again in this launch");
        assertFalse(cache.contains(UploadQueueTest.cap(1).hashHex(), 1));
        assertEquals(List.of(), onWall);
    }
}
