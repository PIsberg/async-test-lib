package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.HeldLocks;

import java.lang.ref.Reference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A read the same in every respect as one just published is not published again (#1729). */
class RepeatedReadsTest {

    private final ExecutorService a = Executors.newSingleThreadExecutor();
    private final ExecutorService b = Executors.newSingleThreadExecutor();
    private final Object owner = new Object();

    @AfterEach
    void stop() {
        TelemetryRegistry.stop();
        a.shutdownNow();
        b.shutdownNow();
    }

    @Test
    void aReadInAHotLoopIsPublishedOnce() throws Exception {
        TelemetryRegistry.start();
        assertEquals(2, published(a, () -> {
            for (int i = 0; i < 10_000; i++) {
                read("C.p");
                read("C.s");
            }
        }));
    }

    @Test
    void aReadAfterTheThreadsOwnWriteIsPublished() throws Exception {
        TelemetryRegistry.start();
        assertEquals(3, published(a, () -> {
            read("C.p");
            write("C.p");
            read("C.p");
            read("C.p");
        }));
    }

    @Test
    void aReadAfterAnotherThreadTouchedTheObjectIsPublished() throws Exception {
        TelemetryRegistry.start();
        published(a, () -> {
            read("C.p");
            read("C.q");
        });
        published(b, () -> read("C.p"));
        assertEquals(2, published(a, () -> {
            read("C.q");
            read("C.p");
        }), "publishing one field again must not bring back what was known about the other");
    }

    @Test
    void aReadUnderOtherLocksOrWithAnotherClockOrInAnotherRoundIsPublished() throws Exception {
        TelemetryRegistry.start();
        Object lock = new Object();
        assertEquals(2, published(a, () -> {
            read("C.p");
            HeldLocks.acquired(lock);
            read("C.p");
            read("C.p");
        }), "another lock");
        assertEquals(1, published(a, () -> {
            HappensBefore.release(lock);
            read("C.p");
            read("C.p");
        }), "another clock");
        published(b, () -> { });
        long round = HappensBefore.round();
        new AtomicityValidator().markInvocationStart();
        assertTrue(HappensBefore.round() > round);
        assertEquals(1, published(a, () -> read("C.p")), "another round");
    }

    @Test
    void aReadAfterTheThreadsLocksWereClearedSeesTheNewSet() throws Exception {
        TelemetryRegistry.start();
        Object lock = new Object();
        assertEquals(3, published(a, () -> {
            HeldLocks.acquired(lock);
            read("C.p");
            HeldLocks.clear(); // the end of an invocation
            read("C.p");
            HeldLocks.acquired(lock);
            read("C.p");
            HeldLocks.clear();
        }), "the set kept from before the clear still held the lock");
    }

    @Test
    void aReadAfterAMarkerOrANewConsumerIsPublished() throws Exception {
        TelemetryRegistry.start();
        assertEquals(1, published(a, () -> read("C.p")));
        assertEquals(0, published(a, () -> read("C.p")));
        published(b, () -> TelemetryRegistry.threadStarting(new Thread(() -> { })));
        assertEquals(1, published(a, () -> read("C.p")), "a marker can change what the next read means");
        TelemetryRegistry.setCallback((threadId, field, isWrite) -> { });
        assertEquals(1, published(a, () -> read("C.p")), "a new consumer has seen nothing yet");
        TelemetryRegistry.publishedByVolatile("C.p");
        assertEquals(1, published(a, () -> read("C.p")), "a fact the consumer asks about at each read");
        TelemetryRegistry.publishedByVolatile("C.p");
        assertEquals(0, published(a, () -> read("C.p")), "a known fact is not news");
        TelemetryRegistry.atomicallyManaged("C.other");
        assertEquals(1, published(a, () -> read("C.p")));
    }

    @Test
    void readsOfAnUnknownOwnerAreAllPublished() throws Exception {
        TelemetryRegistry.start();
        assertEquals(2, published(a, () -> {
            record(null, "C.p", false);
            record(null, "C.p", false);
        }));
    }

    @Test
    void twoThreadsPublishingAtOnceBothPublishTheirNextRead() {
        RepeatedReads one = new RepeatedReads();
        RepeatedReads two = new RepeatedReads();
        assertTrue(starts(one));
        assertTrue(starts(two));
        one.published();
        two.published();
        assertTrue(starts(one), "the other access may have come after this thread's in the ring");
        one.published();
        assertTrue(starts(two));
        two.published();
        assertFalse(starts(two), "with no one else there the repeat is left out");
    }

    @Test
    void anAccessThatReachesTheRingLateEndsWhatAnotherThreadKnows() {
        RepeatedReads late = new RepeatedReads();
        RepeatedReads early = new RepeatedReads();
        assertTrue(starts(late));
        assertTrue(starts(early));
        early.published();
        late.published();
        assertTrue(starts(early), "the late access is in the ring after the early read");
    }

    @Test
    void twoObjectsThatShareASlotAreKeptApart() {
        int first = 4711;
        int second = first + 1;
        while (!sharesEverything(first, second)) {
            second++;
        }
        RepeatedReads reads = new RepeatedReads();
        assertTrue(starts(reads, first));
        reads.published();
        assertTrue(starts(reads, second));
    }

    /** Whether the two land in one slot and, for one field, at one place of a thread's memory. */
    private static boolean sharesEverything(int first, int second) {
        int difference = first * 0x9E3779B9 ^ second * 0x9E3779B9;
        return difference >>> 20 == 0 && (difference >>> 8 & 15) == 0;
    }

    @Test
    void aChangeThatArrivesWhileAReadIsPublishedCountsAsLater() {
        RepeatedReads reads = new RepeatedReads();
        assertTrue(starts(reads));
        RepeatedReads.forgetAll();
        reads.published();
        assertTrue(starts(reads));
    }

    /** What an event that is not a field access changes is not known here, so each one starts over. */
    @Test
    void everyOtherEventMakesTheThreadsStartOver() throws Exception {
        // The whole package, so an event stays checked when the code that publishes it moves to another class (#2333).
        List<Path> sources;
        try (Stream<Path> files = Files.list(Path.of("src/main/java/se/deversity/asynctest/telemetry"))) {
            sources = files.filter(file -> file.toString().endsWith(".java")).toList();
        }
        Pattern event = Pattern.compile("BUFFER\\.publish\\(Thread[^;]*;\n\\s*([^\n]*)");
        int found = 0;
        for (Path file : sources) {
            Matcher events = event.matcher(Files.readString(file).replace("\r\n", "\n"));
            while (events.find()) {
                found++;
                assertEquals("RepeatedReads.forgetAll();", events.group(1), file + ": " + events.group());
            }
        }
        assertTrue(found >= 12, "the pattern no longer finds the events: " + found);
    }

    private static boolean starts(RepeatedReads reads) {
        return starts(reads, 4711);
    }

    private static boolean starts(RepeatedReads reads, int identity) {
        return reads.starts(identity, "C.p", false, false, Integer.MIN_VALUE, false, 0L, 0, 0, null, 1L);
    }

    /** Random programs of three threads: leaving out repeats never changes what is reported. */
    @Test
    void theFindingsAreTheSameWithAndWithoutRepeats() throws Exception {
        int reported = 0;
        int leftOut = 0;
        List<ExecutorService> threads = List.of(a, b, Executors.newSingleThreadExecutor());
        try {
            for (int seed = 0; seed < 3_000; seed++) {
                Random random = new Random(seed);
                AtomicityValidator all = new AtomicityValidator();
                AtomicityValidator few = new AtomicityValidator();
                List<RepeatedReads> reads = List.of(new RepeatedReads(), new RepeatedReads(), new RepeatedReads());
                Object[] owners = {new Object(), new Object()};
                Object[] locks = {new Object(), new Object()};
                RepeatedReads.forgetAll();
                int rounds = 1 + random.nextInt(3);
                for (int round = 0; round < rounds; round++) {
                    for (int step = 0; step < 25; step++) {
                        int who = random.nextInt(3);
                        int kind = random.nextInt(12);
                        int what = random.nextInt(2);
                        Object target = owners[random.nextInt(2)];
                        leftOut += threads.get(who).submit(() -> step(kind, what, target, locks[what],
                                reads.get(who), all, few)).get();
                    }
                    for (ExecutorService thread : threads) {
                        thread.submit(HeldLocks::clear).get();
                    }
                    all.markInvocationStart();
                    few.markInvocationStart();
                }
                TreeSet<String> expected = new TreeSet<>(findings(all));
                assertEquals(expected, new TreeSet<>(findings(few)), "seed " + seed);
                Reference.reachabilityFence(owners); // a collected owner's history is let go of
                reported += few.analyzeAtomicity().hasIssues() ? 1 : 0;
            }
        } finally {
            threads.get(2).shutdownNow();
        }
        assertTrue(reported > 300 && reported < 2_900, "the programs must be a mix of racy and clean: " + reported);
        assertTrue(leftOut > 3_000, "and must hold repeats to leave out: " + leftOut);
    }

    private static int step(int kind, int what, Object target, Object lock, RepeatedReads reads,
                            AtomicityValidator all, AtomicityValidator few) {
        if (kind == 0) {
            HeldLocks.acquired(lock);
            HappensBefore.acquire(lock);
            return 0;
        }
        if (kind == 1 && HeldLocks.holds(lock)) {
            HappensBefore.release(lock);
            HeldLocks.released(lock);
            return 0;
        }
        boolean write = kind == 2;
        String field = what == 0 ? "C.f" : "C.g";
        int identity = System.identityHashCode(target);
        long thread = Thread.currentThread().threadId();
        long held = HeldLocks.lockFingerprint(write);
        HappensBefore.Stamp stamp = HappensBefore.current();
        long round = HappensBefore.round();
        all.recordFieldAccessUnderLocks(field, null, write, thread, held, 0, 0, false,
                Integer.MIN_VALUE, identity, 0, target, stamp, round);
        if (!reads.starts(identity, field, write, false, Integer.MIN_VALUE, false, held, 0, 0, stamp, round)) {
            return 1;
        }
        few.recordFieldAccessUnderLocks(field, null, write, thread, held, 0, 0, false,
                Integer.MIN_VALUE, identity, 0, target, stamp, round);
        reads.published();
        return 0;
    }

    private static List<String> findings(AtomicityValidator validator) {
        List<String> out = new ArrayList<>();
        validator.analyzeAtomicity().toString().lines()
                .map(line -> line.replaceAll("[0-9]+ (read|access|time)", "N $1")).forEach(out::add);
        return out;
    }

    private long published(ExecutorService thread, Runnable body) throws Exception {
        return thread.submit((Callable<Long>) () -> {
            long before = TelemetryRegistry.publishedEvents();
            body.run();
            return TelemetryRegistry.publishedEvents() - before;
        }).get();
    }

    private void read(String field) {
        record(owner, field, false);
    }

    private void write(String field) {
        record(owner, field, true);
    }

    private static void record(Object owner, String field, boolean isWrite) {
        TelemetryRegistry.recordAccess(owner, null, null, Thread.currentThread().threadId(), field, isWrite,
                false, Integer.MIN_VALUE, false, false);
    }
}
