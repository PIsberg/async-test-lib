package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NioSelectorConcurrencyDetectorTest {

    private Selector selector;
    private final List<Pipe> pipes = new ArrayList<>();

    @BeforeEach
    void open() throws IOException {
        selector = Selector.open();
    }

    @AfterEach
    void close() throws IOException {
        selector.close();
        for (Pipe p : pipes) {
            p.source().close();
            p.sink().close();
        }
    }

    private Pipe.SourceChannel source() {
        try {
            Pipe p = Pipe.open();
            pipes.add(p);
            p.source().configureBlocking(false);
            return p.source();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Object> issues(NioSelectorConcurrencyDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    private static void onThread(String name, Runnable r) throws InterruptedException {
        Thread t = new Thread(r, name);
        t.start();
        t.join();
    }

    /** One pass of an event loop: select, then drain the selected keys. */
    private void loopPass(NioSelectorConcurrencyDetector d) {
        try {
            d.recordSelect(selector);
            selector.selectNow();
            d.recordKeySetAccess(selector);
            selector.selectedKeys().clear();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void register(NioSelectorConcurrencyDetector d) {
        try {
            source().register(selector, SelectionKey.OP_READ);
            d.recordRegister(selector);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new NioSelectorConcurrencyDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void aSingleThreadedLoopIsSilent() {
        var d = new NioSelectorConcurrencyDetector();
        register(d);
        loopPass(d);
        loopPass(d);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void keySetReadOffTheLoopIsARace() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        onThread("stats", () -> {
            d.recordKeySetAccess(selector);
            selector.selectedKeys().size();
        });
        var report = d.analyze();
        assertEquals(List.of("keySetRace"), issues(d), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = report.structuredViolations.get(0).attributes();
        assertEquals("selector@1", a.get("selector"));
        assertTrue(String.valueOf(a.get("last")).contains("stats"));
        assertTrue(String.valueOf(a.get("last")).contains("event-loop"));
    }

    /** Reads the selected-key set inside its own monitor, which select() also takes. */
    private void underTheKeySetMonitor(NioSelectorConcurrencyDetector d, Runnable use) {
        Set<SelectionKey> keys = selector.selectedKeys();
        synchronized (keys) {
            try (var held = HeldLocks.holding(keys)) {
                d.recordKeySetAccess(selector);
                use.run();
            }
        }
    }

    @Test
    void keySetUseSynchronizedOnTheSelectedKeySetOnBothSidesIsSilent() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> {
            try {
                d.recordSelect(selector);
                selector.selectNow();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            underTheKeySetMonitor(d, () -> selector.selectedKeys().clear());
        });
        onThread("stats", () -> underTheKeySetMonitor(d, () -> selector.selectedKeys().size()));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void synchronizingOnlyTheReaderStillRacesWithAnUnsynchronizedDrain() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));          // drains without the set's monitor
        onThread("stats", () -> underTheKeySetMonitor(d, () -> selector.selectedKeys().size()));
        var report = d.analyze();
        assertEquals(List.of("keySetRace"), issues(d), report::toString);
        assertTrue(String.valueOf(report.structuredViolations.get(0).attributes().get("last")).contains("key set"));
    }

    @Test
    void twoThreadsSharingAUserLockForTheKeySetAreSilent() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        Object lock = new Object();
        Runnable drain = () -> {
            synchronized (lock) {
                try (var held = HeldLocks.holding(lock)) {
                    d.recordKeySetAccess(selector);
                    selector.selectedKeys().clear();
                }
            }
        };
        onThread("drain-1", drain);
        onThread("drain-2", drain);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void registerOffTheLoopWithoutWakeupIsReported() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        onThread("acceptor", () -> register(d));
        var report = d.analyze();
        assertEquals(List.of("registerWithoutWakeup"), issues(d), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        assertTrue(String.valueOf(report.structuredViolations.get(0).attributes().get("last")).contains("acceptor"));
    }

    @Test
    void interestOpsChangedOffTheLoopWithoutWakeupIsReported() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        onThread("writer", () -> d.recordInterestOpsChange(selector));
        assertEquals(List.of("registerWithoutWakeup"), issues(d));
    }

    @Test
    void registerFollowedByWakeupIsSilent() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        onThread("acceptor", () -> {
            register(d);
            d.recordWakeup(selector);
            selector.wakeup();
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aWakeupBeforeTheRegisterDoesNotCount() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        onThread("acceptor", () -> {
            d.recordWakeup(selector);
            selector.wakeup();
            register(d);
        });
        assertEquals(List.of("registerWithoutWakeup"), issues(d));
    }

    @Test
    void registerWithNoLoopSelectingIsSilent() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("setup", () -> register(d));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void anOpenSelectorAtRoundEndIsUnclosed() throws IOException {
        var d = new NioSelectorConcurrencyDetector();
        Selector leaked = Selector.open();
        try {
            d.recordOpened(leaked);
            d.markInvocationStart();
            var report = d.analyze();
            assertEquals(List.of("unclosedSelector"), issues(d), report::toString);
            assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity());
        } finally {
            leaked.close();
        }
    }

    @Test
    void aClosedSelectorIsNotUnclosed() throws IOException {
        var d = new NioSelectorConcurrencyDetector();
        Selector closed = Selector.open();
        d.recordOpened(closed);
        closed.close();
        d.markInvocationStart();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void roundsAreJudgedSeparatelyAndCountsAccumulate() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        onThread("event-loop", () -> loopPass(d));
        d.markInvocationStart();
        onThread("acceptor", () -> register(d));
        assertFalse(d.analyze().hasIssues(), "the select and the register were in different rounds");
        for (int round = 0; round < 3; round++) {
            d.markInvocationStart();
            onThread("event-loop", () -> loopPass(d));
            onThread("acceptor", () -> register(d));
        }
        var a = d.analyze();
        assertEquals(1, a.structuredViolations.size());
        assertEquals(3, a.structuredViolations.get(0).attributes().get("count"));
        assertEquals(a.violations, d.analyze().violations);
    }

    @Test
    void nullsAndReset() throws InterruptedException {
        var d = new NioSelectorConcurrencyDetector();
        d.recordOpened(null);
        d.recordSelect(null);
        d.recordKeySetAccess(null);
        d.recordRegister(null);
        d.recordInterestOpsChange(null);
        d.recordWakeup(null);
        assertFalse(d.analyze().hasIssues());
        onThread("event-loop", () -> loopPass(d));
        onThread("acceptor", () -> register(d));
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }
}
