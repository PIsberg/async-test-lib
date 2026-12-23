package se.deversity.asynctest.example.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Settings loaded from one file per key, cached.
 *
 * <p>{@link #readingUnderTheLock} reads a missing key's file inside the cache's monitor, so every
 * lookup, hit or miss, waits for whichever thread is on the disk. {@link #readingOutsideTheLock}
 * checks under the monitor, reads with no lock held and publishes with {@code putIfAbsent}.
 * {@link Probe} is where a test watches each read, together with the lock held around it.
 */
public final class SettingsCache {

    /** Told around each file read. */
    public interface Probe {
        /** A probe that watches nothing. */
        Probe NONE = new Probe() { };

        /**
         * A file is about to be read.
         *
         * @param file the file
         */
        default void reading(Path file) { }

        /**
         * The cache's monitor was entered for a read; the returned handle is closed on exit.
         *
         * @param cache the monitor
         * @return closed when the monitor is released
         */
        default AutoCloseable holding(Object cache) {
            return () -> { };
        }
    }

    private final Path dir;
    private final boolean readOutsideTheLock;
    private final Probe probe;
    private final Map<String, String> entries = new HashMap<>();

    private SettingsCache(Path dir, boolean readOutsideTheLock, Probe probe) {
        this.dir = dir;
        this.readOutsideTheLock = readOutsideTheLock;
        this.probe = probe;
    }

    /**
     * @param dir   one file per key
     * @param probe where a test watches
     * @return a cache that reads inside its monitor
     */
    public static SettingsCache readingUnderTheLock(Path dir, Probe probe) {
        return new SettingsCache(dir, false, probe);
    }

    /**
     * @param dir   one file per key
     * @param probe where a test watches
     * @return a cache that reads with no lock held
     */
    public static SettingsCache readingOutsideTheLock(Path dir, Probe probe) {
        return new SettingsCache(dir, true, probe);
    }

    /**
     * @param key the setting
     * @return its value, read from {@code dir/key} on the first lookup
     */
    public String get(String key) {
        if (readOutsideTheLock) {
            synchronized (this) {
                String hit = entries.get(key);
                if (hit != null) {
                    return hit;
                }
            }
            String loaded = read(key);
            synchronized (this) {
                String raced = entries.putIfAbsent(key, loaded);
                return raced == null ? loaded : raced;
            }
        }
        synchronized (this) {
            try (AutoCloseable held = probe.holding(this)) {
                return entries.computeIfAbsent(key, this::read);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Forgets every cached value, so the next lookups read again. */
    public synchronized void clear() {
        entries.clear();
    }

    private String read(String key) {
        Path file = dir.resolve(key);
        probe.reading(file);
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
