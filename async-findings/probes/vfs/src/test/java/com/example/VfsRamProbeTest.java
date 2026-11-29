package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.vfs2.FileObject;
import org.apache.commons.vfs2.impl.StandardFileSystemManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Commons VFS on its in-memory (ram://) provider: each thread writes and reads back its own file
 * correctly while others list the shared folder; resolveFile on a shared name never throws; at the end the folder
 * lists exactly the files that were created.
 */
class VfsRamProbeTest {
    private StandardFileSystemManager vfs;
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();
    private String root;

    @BeforeEach
    void setUp() throws Exception {
        vfs = new StandardFileSystemManager();
        vfs.init();
        root = "ram:///probe" + System.nanoTime();
        vfs.resolveFile(root).createFolder();
    }

    @AfterEach
    void tearDown() throws Exception {
        int listed = vfs.resolveFile(root).getChildren().length;
        vfs.close();
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(10).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "VFS calls that threw");
        assertEquals(0, wrong.get(), "files that did not read back what was written");
        assertEquals(next.get(), listed, "files listed in the folder vs created");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void writeReadList() {
        int i = next.incrementAndGet();
        try {
            FileObject f = vfs.resolveFile(root + "/f" + i);
            f.createFile();
            String text = "v" + i;
            try (OutputStream out = f.getContent().getOutputStream()) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            String back;
            try (InputStream in = f.getContent().getInputStream()) {
                back = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!text.equals(back)) wrong.incrementAndGet();
            if (ThreadLocalRandom.current().nextInt(4) == 0) vfs.resolveFile(root).getChildren();
        } catch (Exception e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
