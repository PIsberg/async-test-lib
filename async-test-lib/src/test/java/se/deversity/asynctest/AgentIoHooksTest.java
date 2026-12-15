package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The blocking I/O hooks (#2185), called as the weaver calls them: each makes the original call,
 * and records it only under a held lock and only for real I/O.
 */
class AgentIoHooksTest {

    @TempDir
    Path dir;

    private final Object cache = new Object();

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static BlockingIoUnderLockDetector.Report report() {
        return AsyncTestContext.blockingIoUnderLockDetector().analyze();
    }

    @Test
    @DisplayName("a file read inside a held monitor is reported, and the read still returns the file")
    void fileReadUnderMonitorIsReported() throws Exception {
        Path file = Files.writeString(dir.resolve("settings"), "timeout=30");
        String text;
        synchronized (cache) {
            try (var held = AsyncTestContext.holdingLock(cache)) {
                text = AgentIoHooks.filesReadString(file);
            }
        }
        assertEquals("timeout=30", text);
        assertTrue(report().hasIssues(), "the woven Files.readString ran inside the monitor: " + report());
    }

    @Test
    @DisplayName("the same read with no lock held records nothing")
    void fileReadOutsideAnyLockIsSilent() throws Exception {
        Path file = Files.writeString(dir.resolve("settings"), "timeout=30");
        assertEquals("timeout=30", AgentIoHooks.filesReadString(file));
        assertFalse(report().hasIssues(), report().toString());
    }

    @Test
    @DisplayName("an in-memory stream or a wrapper typed InputStream records nothing under a lock")
    void inMemoryStreamUnderMonitorIsSilent() throws Exception {
        InputStream memory = new ByteArrayInputStream(new byte[] {1, 2});
        InputStream buffered = new BufferedInputStream(new ByteArrayInputStream(new byte[] {3}));
        synchronized (cache) {
            try (var held = AsyncTestContext.holdingLock(cache)) {
                assertEquals(1, AgentIoHooks.streamRead(memory));
                assertEquals(3, AgentIoHooks.streamRead(buffered));
            }
        }
        assertFalse(report().hasIssues(), report().toString());
    }

    @Test
    @DisplayName("a FileInputStream read inside a held monitor is reported")
    void fileStreamReadUnderMonitorIsReported() throws Exception {
        Path file = Files.writeString(dir.resolve("data"), "x");
        try (InputStream in = new FileInputStream(file.toFile())) {
            synchronized (cache) {
                try (var held = AsyncTestContext.holdingLock(cache)) {
                    assertEquals('x', AgentIoHooks.streamRead(in));
                }
            }
        }
        assertTrue(report().hasIssues(), report().toString());
    }

    @Test
    @DisplayName("a file and a channel stream are real I/O; memory and wrappers are not")
    void realIoTellsFileAndChannelStreamsFromMemory() throws Exception {
        Path file = Files.writeString(dir.resolve("data"), "x");
        try (InputStream in = new FileInputStream(file.toFile());
             InputStream channelStream = Files.newInputStream(file);
             FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
             InputStream fromChannel = Channels.newInputStream(channel)) {
            assertTrue(AgentIoHooks.realIo(in));
            assertTrue(AgentIoHooks.realIo(channelStream), channelStream.getClass().getName());
            assertTrue(AgentIoHooks.realIo(fromChannel), fromChannel.getClass().getName());
        }
        assertFalse(AgentIoHooks.realIo(new ByteArrayInputStream(new byte[0])));
        assertFalse(AgentIoHooks.realIo(new BufferedInputStream(new ByteArrayInputStream(new byte[0]))));
    }

    @Test
    @DisplayName("a numeric or empty host is parsed, not looked up, and is not I/O")
    void numericHostIsLiteral() {
        assertTrue(AgentIoHooks.literal(null));
        assertTrue(AgentIoHooks.literal(""));
        assertTrue(AgentIoHooks.literal("127.0.0.1"));
        assertTrue(AgentIoHooks.literal("::1"));
        assertFalse(AgentIoHooks.literal("example.com"));
        assertFalse(AgentIoHooks.literal("1password.com"));
    }

    @Test
    @DisplayName("a numeric lookup under a lock records nothing")
    void numericLookupUnderMonitorIsSilent() throws Exception {
        synchronized (cache) {
            try (var held = AsyncTestContext.holdingLock(cache)) {
                AgentIoHooks.inetGetByName("127.0.0.1");
            }
        }
        assertFalse(report().hasIssues(), report().toString());
    }
}
