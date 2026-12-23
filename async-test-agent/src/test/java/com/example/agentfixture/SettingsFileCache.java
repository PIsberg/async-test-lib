package com.example.agentfixture;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A settings cache that reads its file the way application code does, recording nothing (#2185).
 *
 * <p>{@link #loadUnderMonitor} reads the file inside the cache's monitor, so every caller waits on
 * the disk behind whoever holds it: the defect. {@link #loadOutsideMonitor} reads first and takes
 * the monitor only to publish what it read: the fix. Both make the same calls, a
 * {@code Files.readString} and a {@code FileInputStream.read}, through the same woven call sites.
 */
public class SettingsFileCache {

    private static final Path FILE = createFile();

    private String settings = "";

    private static Path createFile() {
        try {
            Path file = Files.createTempFile("settings-file-cache", ".properties");
            Files.writeString(file, "timeout=30\n");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read() throws IOException {
        String text = Files.readString(FILE);
        try (FileInputStream in = new FileInputStream(FILE.toFile())) {
            in.read();
        }
        return text;
    }

    /**
     * Reads the file while holding the cache's monitor: the defect.
     *
     * @return the settings text
     * @throws IOException if the file cannot be read
     */
    public synchronized String loadUnderMonitor() throws IOException {
        settings = read();
        return settings;
    }

    /**
     * Reads the file, then takes the monitor only to publish it: the fix.
     *
     * @return the settings text
     * @throws IOException if the file cannot be read
     */
    public String loadOutsideMonitor() throws IOException {
        String text = read();
        synchronized (this) {
            settings = text;
        }
        return text;
    }
}
