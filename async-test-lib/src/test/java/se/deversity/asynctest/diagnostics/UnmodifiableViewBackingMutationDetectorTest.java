package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Vector;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A view read by one thread while another changes the collection behind it, and what keeps the two apart (#2323). */
class UnmodifiableViewBackingMutationDetectorTest {

    private final UnmodifiableViewBackingMutationDetector detector = new UnmodifiableViewBackingMutationDetector();
    private final List<String> items = new ArrayList<>(List.of("tea"));
    private final List<String> view = Collections.unmodifiableList(items);

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    private Violation theFinding() {
        assertEquals(1, findings().size(), findings()::toString);
        return findings().get(0);
    }

    private static void onAnotherThread(Runnable work) throws InterruptedException {
        Thread other = new Thread(work, "other");
        other.start();
        other.join();
    }

    @Test
    void aReadThroughAViewAndAWriteBehindItAreReported() throws InterruptedException {
        detector.recordBackingWrite(items);
        onAnotherThread(() -> detector.recordViewRead(view, items));

        Violation v = theFinding();
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("Collections.unmodifiableList", v.attributes().get("view"));
        assertEquals("ArrayList", v.attributes().get("type"));
        assertEquals("a read through Collections.unmodifiableList on thread 'other'", v.attributes().get("other"));
        assertTrue(v.message().contains("a write on thread '" + Thread.currentThread().getName() + "'"), v::message);
        assertTrue(detector.analyze().toString().contains("List.copyOf"), "the report names the fix");
    }

    @Test
    void whicheverComesFirst() throws InterruptedException {
        detector.recordViewRead(view, items);
        onAnotherThread(() -> detector.recordBackingWrite(items));

        assertEquals("Collections.unmodifiableList", theFinding().attributes().get("view"));
    }

    @Test
    void bothPlacesAreNamedOnceBothUsesCameAgain() throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            detector.recordBackingWrite(items);
            onAnotherThread(() -> detector.recordViewRead(view, items));
        }

        assertEquals(2, theFinding().sites().size(), findings()::toString);
        assertTrue(detector.analyze().toString().contains("accessed at: "), detector.analyze()::toString);
    }

    @Test
    void oneThreadIsSilent() {
        detector.recordBackingWrite(items);
        detector.recordViewRead(view, items);

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void readersAloneAreSilent() throws InterruptedException {
        detector.recordViewRead(view, items);
        onAnotherThread(() -> detector.recordViewRead(Collections.unmodifiableCollection(items), items));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void twoUsesOfTheCollectionItselfAreAnotherDetectorsToJudge() throws InterruptedException {
        detector.recordBackingWrite(items);
        onAnotherThread(() -> detector.recordBackingWrite(items));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aCommonLockIsSilentAndTheViewsOwnMonitorIsNone() throws InterruptedException {
        synchronized (items) {
            detector.recordBackingWrite(items);
        }
        onAnotherThread(() -> {
            synchronized (items) {
                detector.recordViewRead(view, items);
            }
        });
        assertTrue(findings().isEmpty(), findings()::toString);

        onAnotherThread(() -> {
            synchronized (view) {
                detector.recordViewRead(view, items);
            }
        });
        assertEquals(1, findings().size(), "the writer holds the list's monitor, not the view's: " + findings());
    }

    @Test
    void aDeclaredLockIsSilent() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        Runnable read = () -> {
            try (HeldLocks.Guard held = HeldLocks.holding(lock)) {
                detector.recordViewRead(view, items);
            }
        };
        try (HeldLocks.Guard held = HeldLocks.holding(lock)) {
            detector.recordBackingWrite(items);
        }
        onAnotherThread(read);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aReadAfterTheHandOffIsSilentUntilTheNextWrite() throws InterruptedException {
        Object handOff = new Object();
        detector.recordBackingWrite(items);
        HappensBefore.release(handOff);
        onAnotherThread(() -> {
            HappensBefore.acquire(handOff);
            detector.recordViewRead(view, items);
        });
        assertTrue(findings().isEmpty(), findings()::toString);

        detector.recordBackingWrite(items);
        assertEquals(1, findings().size(), "nothing told the writer that the reader was through: " + findings());
    }

    @Test
    void usesOfTwoRoundsAreNotCompared() throws InterruptedException {
        detector.recordBackingWrite(items);
        detector.markInvocationStart();
        onAnotherThread(() -> detector.recordViewRead(view, items));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void oneListMadePerRoundIsOneFinding() throws InterruptedException {
        for (int round = 0; round < 3; round++) {
            List<String> perRound = new ArrayList<>();
            boolean writeFirst = round % 2 == 0;
            Runnable read = () -> detector.recordViewRead(Collections.unmodifiableList(perRound), perRound);
            Runnable write = () -> detector.recordBackingWrite(perRound);
            (writeFirst ? write : read).run();
            onAnotherThread(writeFirst ? read : write);
            detector.markInvocationStart();
        }

        assertEquals(3, theFinding().attributes().get("collections"));
        assertEquals("3 of type ArrayList", theFinding().attributes().get("collection"));
    }

    @Test
    void manyUsesInOneRoundKeepTheLatestOfEachThread() throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            onAnotherThread(() -> detector.recordViewRead(view, items));
        }
        assertTrue(findings().isEmpty(), findings()::toString);

        detector.recordBackingWrite(items);
        assertEquals(1, findings().size(), findings()::toString);
    }

    @Test
    void aWovenCallOnAnUnmodifiableViewChangesNothing() throws InterruptedException {
        detector.agentAccess(items, "size", false);
        onAnotherThread(() -> detector.agentAccess(view, "add", true));
        detector.agentAccess(view, "size", false);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aWovenCallOnAListOfTheProgramsOwnIsItsOwnAffair() throws InterruptedException {
        class Guarded extends ArrayList<String> {
            private static final long serialVersionUID = 1L;
        }
        List<String> guarded = new Guarded();
        List<String> itsView = Collections.unmodifiableList(guarded);
        detector.agentAccess(guarded, "add", true);
        onAnotherThread(() -> detector.recordViewRead(itsView, guarded));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aWovenCallOnACollectionThatLocksInsideIsItsOwnAffair() throws InterruptedException {
        for (List<String> locking : List.<List<String>>of(new CopyOnWriteArrayList<>(), new Vector<>(),
                Collections.synchronizedList(new ArrayList<>()))) {
            detector.agentAccess(locking, "add", true);
            onAnotherThread(() -> detector.agentAccess(locking.subList(0, 0), "size", false));
            detector.agentAccess(locking, "add", true);
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aRefusedWriteToAnImmutableListIsNone() throws InterruptedException {
        List<String> constant = List.of("a", "b", "c");
        detector.agentAccess(constant, "add", true);
        onAnotherThread(() -> detector.agentAccess(constant.subList(0, 2), "add", true));
        detector.agentAccess(constant, "size", false);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void viewsAreCalledWhatTheProgramCalledToGetThem() {
        Map<String, String> map = new HashMap<>();
        assertEquals(List.of("Collections.unmodifiableList", "Collections.unmodifiableMap", "Collections.unmodifiableSet",
                        "List.subList", "Map.keySet", "Map.values", "Map.entrySet", "String"),
                List.of(view, Collections.unmodifiableMap(map), Collections.unmodifiableSet(map.keySet()),
                                items.subList(0, 1), map.keySet(), map.values(), map.entrySet(), "no view").stream()
                        .map(v -> LiveViews.nameOf(v.getClass())).toList());
    }

    @Test
    void nullsAreIgnored() {
        detector.recordBackingWrite(null);
        detector.recordViewRead(null, items);
        detector.recordViewRead(view, null);

        assertFalse(detector.analyze().hasIssues());
    }
}
