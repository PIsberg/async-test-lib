package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The file behind a channel, as the woven lock hooks find it (#2188). */
class FileChannelPathsTest {

    @TempDir
    Path dir;

    @Test
    void anAsynchronousChannelIsKnownOnlyOnceTheWovenOpenRememberedIt() throws IOException {
        Path file = Files.createFile(dir.resolve("journal.log"));
        try (AsynchronousFileChannel channel = AsynchronousFileChannel.open(file, StandardOpenOption.WRITE)) {
            assertNull(FileChannelPaths.of(channel), "nothing remembered before the woven open");
            FileChannelPaths.opened(channel, file);
            assertEquals(file, FileChannelPaths.of(channel));
        }
    }

    @Test
    void aFileChannelNamesItsOwnFileOrNothing() throws IOException {
        Path file = Files.createFile(dir.resolve("data.bin"));
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            Path found = FileChannelPaths.of(channel);
            // Without the agent sun.nio.ch is closed and the answer is null; with it, the file.
            assertTrue(found == null || found.toAbsolutePath().equals(file.toAbsolutePath()),
                    "a channel must name its own file or none, never another: " + found);
        }
    }
}
