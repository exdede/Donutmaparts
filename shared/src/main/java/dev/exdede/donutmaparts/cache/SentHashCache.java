package dev.exdede.donutmaparts.cache;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Append-only local record of pixel hashes this client has already sent.
 * One 64-char hex hash per line. Loaded fully into memory at startup. Only
 * saves sending a map twice, so a broken or blocked file is never an error.
 */
public class SentHashCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("donutmaparts");

    private final Path file;
    private final Set<String> hashes = new HashSet<>();
    private boolean writeFailed;

    public SentHashCache(Path file) {
        this.file = file;
        if (!Files.isRegularFile(file)) return;
        try {
            // Not UTF-8: that throws on the first broken byte, and one bad line
            // must not cost the good ones or stop the game from starting.
            for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
                String trimmed = line.trim();
                if (trimmed.length() == 64) hashes.add(trimmed);
            }
        } catch (IOException e) {
            LOGGER.warn("could not read {}, maps sent before may be sent once more", file, e);
        }
    }

    public synchronized boolean contains(String hashHex) {
        return hashes.contains(hashHex);
    }

    public synchronized void add(String hashHex) {
        if (hashHex == null || hashHex.length() != 64) return;
        if (!hashes.add(hashHex)) return;
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, hashHex + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // Remembered until the game closes. The wall answers "duplicate" after that.
            if (!writeFailed) LOGGER.warn("could not write {}", file, e);
            writeFailed = true;
        }
    }

    public synchronized int size() {
        return hashes.size();
    }
}
