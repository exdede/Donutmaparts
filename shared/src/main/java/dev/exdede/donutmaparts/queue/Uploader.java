package dev.exdede.donutmaparts.queue;

import dev.exdede.donutmaparts.cache.SentHashCache;
import dev.exdede.donutmaparts.net.BackendClient;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Sends batches from the queue to the wall and files each answer. Pure Java,
 * no Minecraft imports, unit tested against a stub server.
 */
public final class Uploader {
    public record Target(BackendClient client, String token, String brandHint) {}

    private static final int MAX_BATCH = 100;

    private final UploadQueue queue;
    private final SentHashCache sentCache;
    private final Supplier<Target> target;
    private final IntConsumer onUploaded;
    private final IntConsumer onWall;
    private final Runnable persist;
    private final Consumer<String> log;

    /**
     * target gives null whenever nothing may be sent; it is asked again before
     * every request. onWall gets the id of every map the wall has now. All
     * callbacks can run on an HTTP thread.
     */
    public Uploader(UploadQueue queue, SentHashCache sentCache, Supplier<Target> target,
                    IntConsumer onUploaded, IntConsumer onWall, Runnable persist, Consumer<String> log) {
        this.queue = queue;
        this.sentCache = sentCache;
        this.target = target;
        this.onUploaded = onUploaded;
        this.onWall = onWall;
        this.persist = persist;
        this.log = log;
    }

    public void flushIfDue(int minItems, long intervalMillis) {
        if (target.get() == null) return;
        if (!queue.shouldFlush(minItems, intervalMillis)) return;
        List<MapCapture> batch = queue.takeBatch(MAX_BATCH);
        if (!batch.isEmpty()) upload(batch);
    }

    private void upload(List<MapCapture> batch) {
        Target to = target.get();
        if (to == null) {
            queue.onBatchResult(batch, false);
            return;
        }
        log.accept("uploading batch of " + batch.size());
        to.client().uploadBatch(to.token(), batch, to.brandHint())
            .thenAccept(results -> {
                queue.onBatchResult(batch, true);
                int uploaded = 0;
                for (var r : results) {
                    switch (r.status()) {
                        case "uploaded", "duplicate", "banned_content" -> {
                            sentCache.add(hashFor(batch, r.mapId()), r.mapId());
                            if (r.status().equals("uploaded")) {
                                uploaded++;
                            } else if (r.status().equals("duplicate")) {
                                queue.setDisplayState(r.mapId(), CaptureState.DUPLICATE);
                            } else {
                                queue.setDisplayState(r.mapId(), CaptureState.BANNED);
                            }
                            if (!r.status().equals("banned_content")) onWall.accept(r.mapId());
                        }
                        case "rejected" -> log.accept("map " + r.mapId() + " rejected");
                        default -> log.accept("map " + r.mapId() + " unknown status " + r.status());
                    }
                }
                onUploaded.accept(uploaded);
                persist.run();
            })
            .exceptionally(e -> {
                log.accept("batch failed: " + e.getMessage());
                // The backend refuses a whole request over one bad map, so
                // halve it until only that map is left out.
                boolean badRequest = String.valueOf(e.getMessage()).contains("HTTP 400");
                if (badRequest && batch.size() > 1) {
                    int half = batch.size() / 2;
                    upload(List.copyOf(batch.subList(0, half)));
                    upload(List.copyOf(batch.subList(half, batch.size())));
                    return null;
                }
                BackendClient.TryLater later = BackendClient.TryLater.in(e);
                if (badRequest) {
                    queue.onRefused(batch);
                } else if (later != null) {
                    queue.onTryLater(batch, later.retryAfterMillis());
                } else if (BackendClient.isUnreachable(e)) {
                    queue.onTryLater(batch, 0);
                } else {
                    queue.onBatchResult(batch, false);
                }
                persist.run();
                return null;
            });
    }

    private static String hashFor(List<MapCapture> batch, int mapId) {
        for (MapCapture c : batch) {
            if (c.mapId() == mapId) return c.hashHex();
        }
        return "";
    }
}
