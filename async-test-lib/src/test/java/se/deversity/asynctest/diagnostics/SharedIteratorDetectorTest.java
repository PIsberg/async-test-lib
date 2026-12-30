package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.Spliterator;

import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.*;

@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class SharedIteratorDetectorTest {

    @Test
    void cleanWhenNoAccess() {
        var d = new SharedIteratorDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void singleThreadAccessIsNotFlagged() {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        Iterator<String> it = list.iterator();
        while (it.hasNext()) {
            d.recordAccess(it, "hasNext");
            it.next();
            d.recordAccess(it, "next");
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void sharedIteratorAcrossThreadsIsFlagged() throws Exception {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        Iterator<String> it = list.iterator();
        d.recordAccess(it, "hasNext");
        d.recordAccess(it, "next");
        Thread t = new Thread(() -> {
            d.recordAccess(it, "hasNext");
            d.recordAccess(it, "next");
        });
        t.start();
        t.join();

        var report = d.analyze();
        assertTrue(report.hasIssues());
        String msg = report.violations.get(0);
        assertTrue(msg.contains("Iterator"));
        assertTrue(msg.contains("2 threads"));
        assertTrue(msg.contains("own monitor count as guarded"));
        assertEquals(1, report.structuredViolations.size());
        assertEquals("SharedIterator", report.structuredViolations.get(0).detector());
        assertEquals("Iterator", report.structuredViolations.get(0).attributes().get("kind"));
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        assertTrue(report.toString().contains("SHARED ITERATOR"));
    }

    @Test
    void sharedListIteratorAcrossThreadsIsFlagged() throws Exception {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        ListIterator<String> it = list.listIterator();
        d.recordAccess(it, "next");
        Thread t = new Thread(() -> d.recordAccess(it, "remove"));
        t.start();
        t.join();

        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertEquals("ListIterator", report.structuredViolations.get(0).attributes().get("kind"));
    }

    @Test
    void sharedSpliteratorAcrossThreadsIsFlagged() throws Exception {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        Spliterator<String> sp = list.spliterator();
        d.recordAccess(sp, "tryAdvance");
        Thread t = new Thread(() -> d.recordAccess(sp, "forEachRemaining"));
        t.start();
        t.join();

        var report = d.analyze();
        assertTrue(report.hasIssues());
        assertEquals("Spliterator", report.structuredViolations.get(0).attributes().get("kind"));
        assertTrue(report.violations.get(0).contains("tryAdvance") || report.violations.get(0).contains("forEachRemaining"));
    }

    @Test
    void distinctInstancesAreTrackedSeparately() throws Exception {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        Iterator<String> shared = list.iterator();
        Iterator<String> solo = list.iterator();

        d.recordAccess(shared, "hasNext");
        d.recordAccess(solo, "hasNext");
        Thread t = new Thread(() -> d.recordAccess(shared, "next"));
        t.start();
        t.join();

        var report = d.analyze();
        assertEquals(1, report.violations.size());
    }

    @Test
    void nullsAreIgnored() {
        var d = new SharedIteratorDetector();
        d.recordAccess(null, "next");
        List<String> list = new ArrayList<>(List.of("a"));
        Iterator<String> it = list.iterator();
        d.recordAccess(it, null);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void analyzeIsIdempotent() throws Exception {
        var d = new SharedIteratorDetector();
        List<String> list = new ArrayList<>(List.of("a", "b", "c"));
        Iterator<String> it = list.iterator();
        d.recordAccess(it, "hasNext");
        Thread t = new Thread(() -> d.recordAccess(it, "next"));
        t.start();
        t.join();

        var first = d.analyze();
        var second = d.analyze();
        assertEquals(first.violations, second.violations);
        assertEquals(first.structuredViolations.size(), second.structuredViolations.size());
        assertEquals(
                first.structuredViolations.get(0).message(),
                second.structuredViolations.get(0).message());
    }

    /** #849, pinning #812: the state lookup and the thread-id set must not allocate per access. */
    @Test
    void recordingATrackedIteratorAllocatesNothingPerAccess() throws InterruptedException {
        var d = new SharedIteratorDetector();
        Iterator<String> it = new ArrayList<String>().iterator();

        long bytes = RecordPathAllocation.measuredBytes(() -> {
            synchronized (it) {
                d.recordAccess(it, "hasNext");
            }
        });

        assertTrue(bytes < RecordPathAllocation.CEILING, "recording an iterator the "
                + "detector already tracks allocated " + bytes + " bytes over "
                + RecordPathAllocation.MEASURED_CALLS + " accesses");
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        SharedIteratorDetector d = new SharedIteratorDetector();
        AbstractInstanceDetectorTest.assertNotRetained(() -> new ArrayList<String>().iterator(), it -> d.recordAccess(it, "next"));
    }

    /** Vert.x's ConcurrentCyclicSequence, cut to its shape: an atomic cursor over an immutable array (#1602). */
    static final class AtomicCyclic implements Iterator<String> {
        private final String[] elements = {"a", "b", "c"};
        private final java.util.concurrent.atomic.AtomicInteger pos = new java.util.concurrent.atomic.AtomicInteger();

        @Override public boolean hasNext() { return true; }
        @Override public String next() { return elements[Math.floorMod(pos.getAndIncrement(), elements.length)]; }
    }

    /** The same iterator with its cursor in a volatile field it only ever swaps. */
    static final class VolatileCyclic implements Iterator<String> {
        private final String[] elements = {"a", "b", "c"};
        private volatile int pos;

        @Override public boolean hasNext() { return true; }
        @Override public synchronized String next() { return elements[Math.floorMod(pos++, elements.length)]; }
    }

    /** A custom iterator with a plain cursor field: confined like any JDK one. */
    static final class PlainCursor implements Iterator<String> {
        private final String[] elements = {"a", "b", "c"};
        private int cursor;

        @Override public boolean hasNext() { return cursor < elements.length; }
        @Override public String next() { return elements[cursor++]; }
    }

    /** Every field final, but the cursor sits in a plain array: no evidence it was written to be shared. */
    static final class ArrayCursor implements Iterator<String> {
        private final String[] elements = {"a", "b", "c"};
        private final int[] cursor = {0};

        @Override public boolean hasNext() { return cursor[0] < elements.length; }
        @Override public String next() { return elements[cursor[0]++]; }
    }

    private static SharedIteratorDetector.Report sharedByTwoThreads(Iterator<String> it) throws InterruptedException {
        var d = new SharedIteratorDetector();
        d.recordAccess(it, "next");
        Thread t = new Thread(() -> d.recordAccess(it, "next"));
        t.start();
        t.join();
        return d.analyze();
    }

    @Test
    void anIteratorWrittenToBeSharedIsNotFlagged() throws Exception {
        for (Iterator<String> designed : List.<Iterator<String>>of(new AtomicCyclic(), new VolatileCyclic())) {
            var report = sharedByTwoThreads(designed);
            assertFalse(report.hasIssues(), designed.getClass().getSimpleName()
                    + " keeps its cursor in an atomic or volatile field and has no plain mutable "
                    + "field, as Vert.x's ConcurrentCyclicSequence does (#1602): " + report);
        }
    }

    @Test
    void aCustomIteratorWithNoSignOfBeingSharedIsStillFlagged() throws Exception {
        for (Iterator<String> confined : List.<Iterator<String>>of(new PlainCursor(), new ArrayCursor())) {
            var report = sharedByTwoThreads(confined);
            assertTrue(report.hasIssues(), confined.getClass().getSimpleName()
                    + " has a plain cursor, or no atomic or volatile field at all: " + report);
        }
    }

    @Test
    void aJdkIteratorIsFlaggedWhateverItsFields() throws Exception {
        for (Iterator<String> jdk : List.<Iterator<String>>of(new ArrayList<>(List.of("a", "b")).iterator(),
                new java.util.concurrent.ConcurrentHashMap<>(java.util.Map.of("a", 1)).keySet().iterator(),
                new java.util.concurrent.CopyOnWriteArrayList<>(List.of("a")).iterator())) {
            assertTrue(sharedByTwoThreads(jdk).hasIssues(), jdk.getClass().getName()
                    + " is a JDK cursor, confined by contract");
        }
    }

    /** A shared iterator with a static counter, which is not the cursor and is skipped. */
    static final class AtomicCyclicWithAStaticCounter implements Iterator<String> {
        static int created;
        private final java.util.concurrent.atomic.AtomicInteger pos = new java.util.concurrent.atomic.AtomicInteger();

        AtomicCyclicWithAStaticCounter() {
            created++;
        }

        @Override public boolean hasNext() { return true; }
        @Override public String next() { return "x" + pos.getAndIncrement(); }
    }

    /** A plain cursor in a superclass. */
    abstract static class PlainBase implements Iterator<String> {
        int cursor;
    }

    /** An atomic field of its own over a superclass's plain cursor. */
    static final class AtomicOverAPlainBase extends PlainBase {
        private final java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger();

        @Override public boolean hasNext() { return cursor < 3; }
        @Override public String next() { seen.incrementAndGet(); return "x" + cursor++; }
    }

    @Test
    void aStaticFieldIsNotTheCursor() throws Exception {
        assertFalse(sharedByTwoThreads(new AtomicCyclicWithAStaticCounter()).hasIssues());
    }

    @Test
    void aPlainCursorInASuperclassIsStillACursor() throws Exception {
        assertTrue(sharedByTwoThreads(new AtomicOverAPlainBase()).hasIssues(),
                "the plain field is inherited, and the walk up the hierarchy must find it");
    }
}
