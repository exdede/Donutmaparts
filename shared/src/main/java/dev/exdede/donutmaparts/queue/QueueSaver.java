package dev.exdede.donutmaparts.queue;

import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Keeps the file of unsent maps up to date. The whole file is written each
 * time, so that happens in the background, only when the set of unsent maps
 * has changed, and not more often than SAVE_EVERY_MILLIS while playing. Pure
 * Java, no Minecraft imports, unit tested.
 */
public final class QueueSaver {
    /** A crash loses the maps of this time at most. */
    public static final long SAVE_EVERY_MILLIS = 30_000;

    private final UploadQueue queue;
    private final FailedQueueStore store;
    private final Executor background;
    private final LongSupplier clockMillis;
    private final Consumer<RuntimeException> onError;
    private final Object writeLock = new Object();
    private volatile long savedChanges;
    private long notBeforeMillis;

    /** Whatever is in the queue already counts as saved: it was just loaded from the file. */
    public QueueSaver(UploadQueue queue, FailedQueueStore store, Executor background,
                      LongSupplier clockMillis, Consumer<RuntimeException> onError) {
        this.queue = queue;
        this.store = store;
        this.background = background;
        this.clockMillis = clockMillis;
        this.onError = onError;
        this.savedChanges = queue.changes();
        this.notBeforeMillis = clockMillis.getAsLong();
    }

    /** Cheap, any thread, call it as often as you like. */
    public synchronized void saveIfDue() {
        long now = clockMillis.getAsLong();
        if (now < notBeforeMillis || queue.changes() == savedChanges) return;
        notBeforeMillis = now + SAVE_EVERY_MILLIS;
        background.execute(this::saveNow);
    }

    /** In the background, but without waiting for the next turn. */
    public void saveSoon() {
        background.execute(this::saveNow);
    }

    /** On this thread. For when the game closes and background threads die with it. */
    public void saveNow() {
        // Snapshot and write share one lock, so an older snapshot cannot land last.
        synchronized (writeLock) {
            // Read before the snapshot: a change in between is saved again, never missed.
            long changes = queue.changes();
            if (changes == savedChanges) return;
            try {
                store.save(queue.unconfirmed());
                savedChanges = changes;
            } catch (RuntimeException e) {
                onError.accept(e); // the old file is still there, and the next turn tries again
            }
        }
    }
}
