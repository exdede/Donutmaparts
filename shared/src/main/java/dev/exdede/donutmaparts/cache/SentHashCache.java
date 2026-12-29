package dev.exdede.donutmaparts.cache;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Append-only local record of the maps this client has already sent, one
 * "hash mapId" per line. The id counts too: every copy of a picture has its
 * own, and the wall learns it only from an upload. Lines with only a hash are
 * from 0.6.0 and older and say nothing about ids, so they are skipped. Loaded
 * fully into memory at startup. Only saves sending a map twice, so a broken or
 * blocked file is never an error.
 */
public class SentHashCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("donutmaparts");

    private static final Pattern LINE = Pattern.compile("[0-9a-f]{64} -?\\d{1,10}");

    private final Path file;
    private final Set<String> sent = new HashSet<>();
    private boolean writeFailed;

    public SentHashCache(Path file) {
        this.file = file;
        if (!Files.isRegularFile(file)) return;
        try {
            // Not UTF-8: that throws on the first broken byte, and one bad line
            // must not cost the good ones or stop the game from starting.
            for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
                String trimmed = line.trim();
                if (LINE.matcher(trimmed).matches()) sent.add(trimmed);
            }
        } catch (IOException e) {
            LOGGER.warn("could not read {}, maps sent before may be sent once more", file, e);
        }
    }

    public synchronized boolean contains(String hashHex, int mapId) {
        return sent.contains(hashHex + " " + mapId);
    }

    public synchronized void add(String hashHex, int mapId) {
        if (hashHex == null || hashHex.length() != 64) return;
        String line = hashHex + " " + mapId;
        if (!sent.add(line)) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // Remembered until the game closes. The wall answers "duplicate" after that.
            if (!writeFailed) LOGGER.warn("could not write {}", file, e);
            writeFailed = true;
        }
    }

    public synchronized int size() {
        return sent.size();
    }
}
