package dev.exdede.donutmaparts.queue;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonWriter;
import dev.exdede.donutmaparts.hash.PixelHasher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Persists captures without a confirmed upload across launches so they
 * can be retried next session. JSON array of {mapId, hash, pixelsBase64}.
 */
public class FailedQueueStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("donutmaparts");

    private final Path file;
    /** load() could not make sense of the file and it is still in its place. */
    private boolean unreadable;

    public FailedQueueStore(Path file) {
        this.file = file;
    }

    public synchronized void save(List<MapCapture> items) {
        try {
            if (unreadable) moveAside();
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            // Written next to the file and moved over it, so a crash halfway
            // through leaves the old file intact.
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE,
                     StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
                 JsonWriter out = new JsonWriter(new BufferedWriter(
                     Channels.newWriter(channel, StandardCharsets.UTF_8)))) {
                out.beginArray();
                for (MapCapture c : items) {
                    out.beginObject();
                    out.name("mapId").value(c.mapId());
                    out.name("hash").value(c.hashHex());
                    out.name("pixelsBase64").value(Base64.getEncoder().encodeToString(c.pixels()));
                    out.endObject();
                }
                out.endArray();
                out.flush();
                channel.force(true);
            }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed writing " + file, e);
        }
    }

    /** Skips entries that are no map. A file that cannot be read at all is kept under another name. */
    public synchronized List<MapCapture> load() {
        List<MapCapture> out = new ArrayList<>();
        if (!Files.isRegularFile(file)) return out;
        JsonArray entries;
        try {
            entries = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray();
        } catch (IOException | RuntimeException e) {
            unreadable = true;
            try {
                moveAside();
            } catch (IOException moveFailed) {
                LOGGER.warn("could not read or move {}, it is left alone", file, moveFailed);
            }
            return out;
        }
        for (JsonElement entry : entries) {
            try {
                out.add(parse(entry.getAsJsonObject()));
            } catch (RuntimeException e) {
                LOGGER.warn("skipped a broken entry in {}", file);
            }
        }
        return out;
    }

    private static MapCapture parse(JsonObject o) {
        String hash = o.get("hash").getAsString();
        byte[] pixels = Base64.getDecoder().decode(o.get("pixelsBase64").getAsString());
        if (hash.length() != 64 || pixels.length != PixelHasher.PIXEL_BYTES) {
            throw new IllegalArgumentException("not a map");
        }
        return new MapCapture(o.get("mapId").getAsInt(), hash, pixels);
    }

    private void moveAside() throws IOException {
        if (Files.exists(file)) {
            Path aside = file.resolveSibling(file.getFileName() + ".unreadable-" + System.currentTimeMillis());
            Files.move(file, aside);
            LOGGER.warn("could not read {}, kept it as {}", file, aside.getFileName());
        }
        unreadable = false;
    }
}
