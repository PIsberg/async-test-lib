package se.deversity.asynctest.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicStampedReference;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ABAProblemDetectorTest {

    /** A woven {@code AtomicReference.compareAndSet}, as its hook runs it. */
    private static <T> boolean swap(ABAProblemDetector.AgentSlot slot, AtomicReference<T> atomic, Object expected,
                                    Object update) {
        return slot.compareAndSet(atomic, null, 0, expected, update, (holder, selector, index, seen, next) -> {
            @SuppressWarnings("unchecked")
            AtomicReference<Object> reference = (AtomicReference<Object>) holder;
            return reference.compareAndSet(seen, next);
        });
    }

    /** Runs {@code body} on another thread and waits for it: the "other thread" of an ABA. */
    private static void onAnotherThread(Runnable body) throws InterruptedException {
        Thread t = new Thread(body, "aba-other");
        t.start();
        t.join();
    }

    @Test
    void noRecordingsReturnNoIssues() {
        ABAProblemDetector detector = new ABAProblemDetector();
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertFalse(report.hasIssues());
    }

    @Test
    void noABACycleNoIssues() {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordValueChange("x", "A", "B");
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertFalse(report.hasIssues());
    }

    @Test
    void aCycleIsCountedAsContextButIsNotAFinding() {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordValueChange("x", "init", "A"); // establish A
        detector.recordValueChange("x", "A", "B");
        detector.recordValueChange("x", "B", "A");    // back to A: a cycle, no compare-and-set
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertTrue(report.variablesWithCycles.containsKey("x"), report.variablesWithCycles.toString());
        assertFalse(report.hasIssues(),
            "a value that goes A to B to A with no compare-and-set relying on A hurts nothing");
    }

    @Test
    void oneThreadTogglingThenCasingIsNotAnAba() {
        // Push then pop on one thread, then that thread's own CAS: nobody held a stale premise.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordValueChange("head", "A", "B");
        detector.recordValueChange("head", "B", "A");
        detector.recordCASAttempt("head", "A", "C", true, "A");
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertFalse(report.hasIssues(),
            "every change was made by the thread whose CAS expected A; that is not ABA: " + report);
    }

    @Test
    void casWhosePremiseWasReadAfterAnotherThreadsToggleIsSilent() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        detector.recordRead("head", "A");                 // premise read after the toggle
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertFalse(detector.analyzeABA().hasIssues(),
            "the CAS expected the value it read after the toggle, which is a fresh premise");
    }

    @Test
    void casWhosePremiseWasReadBeforeAnotherThreadsToggleIsAnAba() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");                 // this thread reads A ...
        onAnotherThread(() -> {                           // ... another swings A -> B -> A ...
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        detector.recordCASAttempt("head", "A", "C", true, "A"); // ... and the stale CAS succeeds
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertTrue(report.hasIssues(), report.toString());
        assertFalse(report.successfulABACases.isEmpty());
        assertTrue(report.toString().contains("HIGH"), report.toString());
    }

    /** Another thread swings the head A to B and back, recording both changes. */
    private static void toggleOnAnotherThread(ABAProblemDetector detector) throws InterruptedException {
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
    }

    /** By hand as under the agent (#1600): a thread that stored to the variable knows what it holds (#1622). */
    @Test
    void aThreadsOwnRecordedStoreRetiresItsRead() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        toggleOnAnotherThread(detector);
        detector.recordValueChange("head", "A", "D");     // this thread's own stores, after the toggle
        detector.recordValueChange("head", "D", "A");
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertFalse(detector.analyzeABA().hasIssues(),
            "the compare-and-set expects the A this thread stored itself: " + detector.analyzeABA());
    }

    @Test
    void aToggleAfterTheThreadsOwnStoreIsStillAnAba() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "D");
        detector.recordRead("head", "A");
        detector.recordValueChange("head", "D", "A");     // its own store: A is what it left there
        toggleOnAnotherThread(detector);
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void anOwnStoreRecordedInTheMiddleOfTheToggleItPrecededIsStillAnAba() throws InterruptedException {
        // This thread stored A over X, another swung A to B and back, and the store's record landed late.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        onAnotherThread(() -> detector.recordValueChange("head", "A", "B"));
        detector.recordValueChange("head", "X", "A");     // X, not B: it ran before the change above
        onAnotherThread(() -> detector.recordValueChange("head", "B", "A"));
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void anOwnStoreOfTheSameValueDoesNotSayWhichSideOfTheToggleItRanOn() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        toggleOnAnotherThread(detector);
        detector.recordValueChange("head", "A", "A");     // may have run before the toggle and been recorded late
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void anOwnStoreOverAValueAnotherCompareAndSetWroteReplacesTheRead() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        toggleOnAnotherThread(detector);
        onAnotherThread(() -> {
            detector.recordRead("head", "A");
            detector.recordCASAttempt("head", "A", "E", true, "A"); // recorded as an attempt only
        });
        detector.recordValueChange("head", "E", "A");
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertFalse(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void anOwnStoreOfAnotherValueDoesNotReplaceTheRead() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        onAnotherThread(() -> detector.recordValueChange("head", "A", "B"));
        detector.recordValueChange("head", "B", "D");     // its own, but the A that comes back is not
        onAnotherThread(() -> detector.recordValueChange("head", "D", "A"));
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void aLateToggleStillCountsWhenTheSwapsOwnChangeIsRecordedAfterTheAttempt() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordCASAttempt("head", "A", "C", true, "A");
        detector.recordValueChange("head", "A", "C");
        toggleOnAnotherThread(detector);                  // recorded late, ran in the window
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void theSwapsOwnChangeRetiresNothingWhicheverSideItIsRecordedOn() throws InterruptedException {
        for (boolean changeFirst : new boolean[] {true, false}) {
            ABAProblemDetector detector = new ABAProblemDetector();
            detector.recordRead("head", "A");
            toggleOnAnotherThread(detector);
            if (changeFirst) {
                detector.recordValueChange("head", "A", "C");
            }
            detector.recordCASAttempt("head", "A", "C", true, "A");
            if (!changeFirst) {
                detector.recordValueChange("head", "A", "C");
            }
            assertTrue(detector.analyzeABA().hasIssues(),
                "a stack's head callback records the swap too, change first " + changeFirst + ": "
                    + detector.analyzeABA());
        }
    }

    @Test
    void whatTheThreadStoresAfterItsCasDoesNotRetireTheReadBeforeIt() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordCASAttempt("head", "A", "C", true, "A");
        onAnotherThread(() -> detector.recordValueChange("head", "A", "B")); // recorded late, ran in the window
        detector.recordValueChange("head", "X", "Y");     // this thread again, after its compare-and-set
        onAnotherThread(() -> detector.recordValueChange("head", "B", "A"));
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void anAbaWhoseChangesAreRecordedAfterTheCasIsStillAnAba() throws InterruptedException {
        // Recording is not atomic with the operation: the other thread really swings A -> B -> A
        // between this thread's read and its compare-and-set, and only records it afterwards.
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<String> head = new AtomicReference<>("A");
        String seen = head.get();
        detector.recordRead("head", seen);
        CountDownLatch toggled = new CountDownLatch(1);
        CountDownLatch casRecorded = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            head.set("B");
            head.set("A");
            toggled.countDown();
            try {
                casRecorded.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;                                   // shows up as a missing finding
            }
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        }, "aba-late-recorder");
        other.start();
        toggled.await();
        boolean swapped = head.compareAndSet(seen, "C");
        detector.recordCASAttempt("head", seen, "C", swapped, head.get());
        casRecorded.countDown();
        other.join();

        assertTrue(swapped, "the stale compare-and-set must succeed for this to be an ABA");
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertTrue(report.hasIssues(),
            "the A -> B -> A happened between the read and the CAS; its records landing after "
                + "the CAS record does not move it: " + report);
    }

    @Test
    void aToggleAfterTheCasHasMovedTheValueOnIsSilent() throws InterruptedException {
        // The CAS left C. For another thread to swing A -> B -> A after it, something first has to
        // take the value off C, and here something does.
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<String> head = new AtomicReference<>("A");
        String seen = head.get();
        detector.recordRead("head", seen);
        boolean swapped = head.compareAndSet(seen, "C");
        detector.recordCASAttempt("head", seen, "C", swapped, head.get());
        onAnotherThread(() -> {
            if (head.compareAndSet("C", "A")) {
                detector.recordValueChange("head", "C", "A");
            }
            if (head.compareAndSet("A", "B")) {
                detector.recordValueChange("head", "A", "B");
            }
            if (head.compareAndSet("B", "A")) {
                detector.recordValueChange("head", "B", "A");
            }
        });
        assertTrue(swapped);
        assertFalse(detector.analyzeABA().hasIssues(),
            "the toggle came after the CAS; the change off C shows it could have");
    }

    @Test
    void theChangeOffTheCasValueCountsWhateverOrderItIsRecordedIn() throws InterruptedException {
        // The same history as above, with the change off C recorded last: record order says
        // nothing about when an operation happened, so it cannot matter here either.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordCASAttempt("head", "A", "C", true, "C");
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        onAnotherThread(() -> detector.recordValueChange("head", "C", "A"));
        assertFalse(detector.analyzeABA().hasIssues());
    }

    @Test
    void aCompareAndSetOffTheCasValueCountsAsMovingItOn() throws InterruptedException {
        // A compare-and-set recorded only as an attempt, not as a change, still moved the value.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordCASAttempt("head", "A", "C", true, "C");
        onAnotherThread(() -> {
            detector.recordRead("head", "C");
            detector.recordCASAttempt("head", "C", "A", true, "A");
        });
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        assertFalse(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void aToggleInALaterRoundIsSilent() throws InterruptedException {
        // The harness orders its rounds, so a change recorded in the next round happened after
        // every compare-and-set of this one, even with nothing recorded taking the value off C:
        // a test building a fresh reference per round under the same name.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        detector.recordCASAttempt("head", "A", "C", true, "C");
        detector.markInvocationStart();
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        assertFalse(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void aReadFromAnEarlierRoundIsNotThePremiseOfALaterCas() throws InterruptedException {
        // A pooled worker runs the body again next round on the same thread. The read it recorded
        // in round 1 is not the premise of its round-2 compare-and-set, which recorded none, and
        // round 1's toggle ended before round 2 began (#810).
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");                 // round 1: a read no CAS consumed
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        detector.markInvocationStart();                   // round 2, the same worker thread
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertFalse(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void aReadInTheRoundOfItsCasIsStillItsPremise() throws InterruptedException {
        // The twin: the round start drops only reads from before it, so a stale premise read in
        // round 2 and toggled behind in round 2 is still an ABA.
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");                 // round 1: a read no CAS consumed
        detector.markInvocationStart();
        detector.recordRead("head", "A");                 // round 2: this CAS's premise
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        detector.recordCASAttempt("head", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues(), detector.analyzeABA().toString());
    }

    @Test
    void aToggleRecordedAfterTheReadCountsAsAfterItWhenItRanBefore() throws InterruptedException {
        // A known limit, pinned (#810). Two threads swing A -> B -> A wholly before this thread
        // reads A, then record the swing after it has recorded the read. Nothing an ABA could hurt
        // happened, and it is reported, because its records are the records of a real ABA: this
        // thread reads A and records it, one thread moves A to B and records it, another moves B
        // back to A and records it. The values cannot tell them apart either, since A is what the
        // read sees whether the toggle ran before it or after it. Reporting both is the choice;
        // a change that silences the first silences the second with it, and this test goes red.
        // This is the recording path only: fed by the agent, each record is taken inside its
        // operation and the first history is silent (#817), see
        // underTheAgentAToggleThatRanBeforeTheReadIsSilentAndTheRealOneStillFires.
        ABAProblemDetector ranBefore = new ABAProblemDetector();
        AtomicReference<String> head = new AtomicReference<>("A");
        CountDownLatch movedAway = new CountDownLatch(1);
        CountDownLatch movedBack = new CountDownLatch(1);
        CountDownLatch readRecorded = new CountDownLatch(1);
        CountDownLatch awayRecorded = new CountDownLatch(1);
        Thread away = new Thread(() -> {
            head.set("B");
            movedAway.countDown();
            awaitQuietly(readRecorded);
            ranBefore.recordValueChange("head", "A", "B");
            awayRecorded.countDown();
        }, "aba-away");
        Thread back = new Thread(() -> {
            awaitQuietly(movedAway);
            head.set("A");
            movedBack.countDown();
            awaitQuietly(awayRecorded);
            ranBefore.recordValueChange("head", "B", "A");
        }, "aba-back");
        away.start();
        back.start();
        movedBack.await();                                // the whole toggle ran ...
        String seen = head.get();                         // ... before this read
        ranBefore.recordRead("head", seen);
        readRecorded.countDown();
        away.join();
        back.join();
        boolean swapped = head.compareAndSet(seen, "C");
        ranBefore.recordCASAttempt("head", seen, "C", swapped, head.get());
        assertTrue(swapped);

        ABAProblemDetector ranAfter = new ABAProblemDetector();
        AtomicReference<String> head2 = new AtomicReference<>("A");
        String seen2 = head2.get();                       // this read ...
        ranAfter.recordRead("head", seen2);
        onAnotherThread(() -> {                           // ... then the whole toggle
            head2.set("B");
            ranAfter.recordValueChange("head", "A", "B");
        });
        onAnotherThread(() -> {
            head2.set("A");
            ranAfter.recordValueChange("head", "B", "A");
        });
        boolean swapped2 = head2.compareAndSet(seen2, "C");
        ranAfter.recordCASAttempt("head", seen2, "C", swapped2, head2.get());
        assertTrue(swapped2);

        assertTrue(ranAfter.analyzeABA().hasIssues(), "the real ABA: " + ranAfter.analyzeABA());
        assertEquals(ranAfter.analyzeABA().successfulABACases,
            ranBefore.analyzeABA().successfulABACases, "the same records draw the same verdict");
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void everyStaleCasIsReportedHoweverManyThereAre() throws InterruptedException {
        // Well past the birthday bound for a 31-bit identity hash (about 54,000 objects), so
        // some twenty pairs of these attempts share a hash. An attempt keyed by its bare hash
        // replaced the one before it, and that one's finding was gone (#763).
        int batches = 30;
        int perBatch = 10_000;
        ABAProblemDetector detector = new ABAProblemDetector();
        for (int b = 0; b < batches; b++) {
            CountDownLatch read = new CountDownLatch(perBatch);
            CountDownLatch toggled = new CountDownLatch(1);
            List<Thread> casThreads = new ArrayList<>(perBatch);
            for (int i = 0; i < perBatch; i++) {
                String next = "n" + (b * perBatch + i);
                casThreads.add(Thread.ofVirtual().start(() -> {
                    detector.recordRead("head", "A");        // each reads A ...
                    read.countDown();
                    try {
                        toggled.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;                              // shows up as a missing finding
                    }
                    detector.recordCASAttempt("head", "A", next, true, "A"); // ... CAS succeeds
                }));
            }
            read.await();
            detector.recordValueChange("head", "A", "B");    // ... after this thread's A -> B -> A
            detector.recordValueChange("head", "B", "A");
            toggled.countDown();
            for (Thread t : casThreads) {
                t.join();
            }
        }
        assertEquals(batches * perBatch, detector.analyzeABA().successfulABACases.size(),
            "every stale compare-and-set set a distinct value, so each is its own finding");
    }

    @Test
    void aFailedCasIsNotAnAba() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("head", "A");
        onAnotherThread(() -> {
            detector.recordValueChange("head", "A", "B");
            detector.recordValueChange("head", "B", "A");
        });
        detector.recordCASAttempt("head", "A", "C", false, "B");
        assertFalse(detector.analyzeABA().hasIssues());
    }

    @Test
    void casWithNoRecordedReadDrawsNoVerdict() throws InterruptedException {
        // Without the read the detector cannot place the premise before or after the toggle.
        ABAProblemDetector detector = new ABAProblemDetector();
        onAnotherThread(() -> {
            detector.recordValueChange("counter", 1, 2);
            detector.recordValueChange("counter", 2, 1);
        });
        detector.recordCASAttempt("counter", 1, 3, true, 1);
        assertFalse(detector.analyzeABA().hasIssues());
    }

    @Test
    void reportToStringNoIssues() {
        ABAProblemDetector detector = new ABAProblemDetector();
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        String text = report.toString();
        assertNotNull(text);
        assertFalse(text.contains("ABA PROBLEM"));
    }

    @Test
    void reportToStringWithIssues() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("val", "A");
        onAnotherThread(() -> {
            detector.recordValueChange("val", "A", "B");
            detector.recordValueChange("val", "B", "A");
        });
        detector.recordCASAttempt("val", "A", "C", true, "A");
        String text = detector.analyzeABA().toString();
        assertTrue(text.contains("ABA PROBLEM"), text);
        assertTrue(text.contains("CAS succeeded despite ABA"), text);
    }

    @Test
    void resetClearsState() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordRead("y", "A");
        onAnotherThread(() -> {
            detector.recordValueChange("y", "A", "B");
            detector.recordValueChange("y", "B", "A");
        });
        detector.recordCASAttempt("y", "A", "C", true, "A");
        assertTrue(detector.analyzeABA().hasIssues());
        detector.reset();
        assertFalse(detector.analyzeABA().hasIssues());
    }

    @Test
    void disabledSkipsRecording() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.disable();
        detector.recordRead("z", "A");
        onAnotherThread(() -> {
            detector.recordValueChange("z", "A", "B");
            detector.recordValueChange("z", "B", "A");
        });
        detector.recordCASAttempt("z", "A", "C", true, "A");
        ABAProblemDetector.ABAReport report = detector.analyzeABA();
        assertFalse(report.hasIssues());
        detector.enable();
    }

    @Test
    void analyze_delegatesToAnalyzeABA() {
        ABAProblemDetector detector = new ABAProblemDetector();
        detector.recordValueChange("x", "start", "A");
        detector.recordValueChange("x", "A", "B");
        detector.recordValueChange("x", "B", "A");

        ABAProblemDetector.ABAReport viaAnalyze = detector.analyze();
        ABAProblemDetector.ABAReport viaAnalyzeABA = detector.analyzeABA();

        assertEquals(viaAnalyzeABA.hasIssues(), viaAnalyze.hasIssues());
        assertEquals(viaAnalyzeABA.toString(), viaAnalyze.toString());
    }

    // ---- Fed by the agent (#817) ----------------------------------------------------------------

    /** A lock-free stack node: its {@code next} is the state an A-B-A leaves stale. */
    private static final class Node {
        Node next;
        Node down;
        Holder holder;
        int size;
        final String name;

        Node(String name) {
            this.name = name;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** Each woven operation, as the agent's hooks run it on the calling thread. */
    @SuppressWarnings("unchecked")
    private static AtomicReference<Object> erased(AtomicReference<?> atomic) {
        return (AtomicReference<Object>) atomic;
    }

    @Test
    void underTheAgentAToggleThatRanBeforeTheReadIsSilentAndTheRealOneStillFires()
            throws InterruptedException {
        // The pin above, with every operation run through the agent's view of the atomic, which
        // takes each record inside the operation's own lock. The toggle that ran wholly before the
        // read is now recorded before it, whatever the threads do afterwards, and the real A-B-A
        // keeps its finding.
        Node a = new Node("A");
        Node b = new Node("B");
        Node c = new Node("C");

        ABAProblemDetector ranBefore = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = ranBefore.agentSlot(head);
        CountDownLatch movedAway = new CountDownLatch(1);
        CountDownLatch movedBack = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        Thread away = new Thread(() -> {
            slot.set(head, b);
            movedAway.countDown();
            awaitQuietly(read);                           // this thread lingers past the read
        }, "aba-away");
        Thread back = new Thread(() -> {
            awaitQuietly(movedAway);
            slot.set(head, a);
            movedBack.countDown();
            awaitQuietly(read);
        }, "aba-back");
        away.start();
        back.start();
        movedBack.await();                                // the whole toggle ran ...
        Object seen = slot.get(head);                     // ... before this read
        read.countDown();
        away.join();
        back.join();
        assertTrue(swap(slot, head, seen, c));
        assertFalse(ranBefore.analyzeABA().hasIssues(),
            "the toggle ran before the read and was recorded before it: " + ranBefore.analyzeABA());

        ABAProblemDetector ranAfter = new ABAProblemDetector();
        AtomicReference<Object> head2 = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot2 = ranAfter.agentSlot(head2);
        Object seen2 = slot2.get(head2);                  // this read ...
        onAnotherThread(() -> slot2.set(head2, b));       // ... then the whole toggle
        onAnotherThread(() -> {
            a.next = b;                                   // A comes back over a different node (#1325)
            swap(slot2, head2, b, a);
        });
        assertTrue(swap(slot2, head2, seen2, c));
        assertTrue(ranAfter.analyzeABA().hasIssues(), "the real ABA: " + ranAfter.analyzeABA());
        assertTrue(ranAfter.analyzeABA().toString().contains("expected A, set to C"),
            ranAfter.analyzeABA().toString());
    }

    @Test
    @SuppressWarnings("deprecation") // the methods 1.16.0 had, which still do what they did
    void theOlderFormsJudgeAsTheNewerDo() throws InterruptedException {
        Node a = new Node("A");
        Node b = new Node("B");
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);
        Object seen = slot.get(head);
        onAnotherThread(() -> slot.set(head, b));
        onAnotherThread(() -> {
            a.next = b;
            assertTrue(slot.compareAndSet(head, b, a));
        });
        assertFalse(slot.compareAndSet(head, b, "C"), "the head is A");
        assertTrue(slot.compareAndSet(head, seen, "C"));
        assertFalse(detector.analyzeABA().hasIssues(), "the attempt that failed used up the read: " + detector.analyzeABA());

        AtomicReference<Object> head2 = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot2 = detector.agentSlot(head2);
        slot2.get(head2);
        onAnotherThread(() -> slot2.set(head2, b));
        onAnotherThread(() -> {
            a.next = null;
            slot2.set(head2, a);
        });
        assertTrue(slot2.compareAndSet(head2, a, "C"));
        assertTrue(detector.analyzeABA().hasIssues(), "the real one: " + detector.analyzeABA());

        ABAProblemDetector stamps = new ABAProblemDetector();
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(a, 5);
        ABAProblemDetector.AgentSlot slot3 = stamps.agentSlot(stamped);
        assertSame(a, slot3.getStampedReference(stamped));
        onAnotherThread(() -> slot3.setStamped(stamped, b, 5));
        onAnotherThread(() -> {
            a.next = b;
            slot3.setStamped(stamped, a, 5);
        });
        assertTrue(slot3.compareAndSetStamped(stamped, a, b, 5, 5, false));
        assertTrue(stamps.analyzeABA().hasIssues(), "its read counts: " + stamps.analyzeABA());
    }

    @Test
    void underTheAgentAValueWithNoMutableStateIsNotAnABA() throws InterruptedException {
        // A state machine read IDLE, others went IDLE -> BUSY -> IDLE, and its compare-and-set
        // from IDLE succeeds: nothing behind IDLE changed, so the premise still holds. The same
        // history of a node, whose next may have moved while it was away, is the finding.
        for (Object idle : List.of(Thread.State.NEW, "idle", 7, new Object())) {
            ABAProblemDetector detector = new ABAProblemDetector();
            AtomicReference<Object> state = erased(new AtomicReference<>(idle));
            ABAProblemDetector.AgentSlot slot = detector.agentSlot(state);
            Object seen = slot.get(state);
            onAnotherThread(() -> slot.set(state, "busy"));
            onAnotherThread(() -> slot.set(state, idle));
            assertTrue(swap(slot, state, seen, "busy"));
            assertFalse(detector.analyzeABA().hasIssues(),
                idle.getClass().getSimpleName() + " carries no state: " + detector.analyzeABA());
        }
    }

    /**
     * A Treiber stack that allocates a node per push: a thread reads the head, another pushes a
     * node on top and pops it again, and the first thread's pop succeeds. The head left and came
     * back, and the node it names is as it was read, so the swap's premise holds.
     */
    @Test
    void underTheAgentAHeadThatComesBackUnchangedIsNotAnABA() throws InterruptedException {
        Node b = new Node("B");
        Node a = new Node("A");
        a.next = b;
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);

        Object seen = slot.get(head);                               // a pop reads the head ...
        Node next = ((Node) seen).next;
        onAnotherThread(() -> {
            Node c = new Node("C");
            c.next = a;
            swap(slot, head, a, c);                         // ... a push lands on top ...
            swap(slot, head, c, c.next);                    // ... and is popped again
        });
        assertTrue(swap(slot, head, seen, next));
        assertFalse(detector.analyzeABA().hasIssues(),
            "A.next is what the pop read, so swapping the head for it is right: " + detector.analyzeABA());
    }

    /** The same stack reusing its nodes: A comes back on top of a different node. */
    @Test
    void underTheAgentANodePushedBackOverADifferentNextIsTheABA() throws InterruptedException {
        Node c = new Node("C");
        Node b = new Node("B");
        Node a = new Node("A");
        b.next = c;
        a.next = b;
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);

        Object seen = slot.get(head);
        Node next = ((Node) seen).next;                             // B, about to leave the stack
        onAnotherThread(() -> {
            swap(slot, head, a, b);                         // pop A
            swap(slot, head, b, c);                         // pop B
            a.next = c;
            swap(slot, head, c, a);                         // push A back, over C
        });
        assertTrue(swap(slot, head, seen, next), "the swap puts the popped B back on the stack");
        assertTrue(detector.analyzeABA().toString().contains("expected A, set to B"),
            detector.analyzeABA().toString());
    }

    /** What the three swaps below share: A over B over C over D, and the thread that read A. */
    private static final class DeepStack {
        final Node d = new Node("D");
        final Node c = new Node("C");
        final Node b = new Node("B");
        final Node a = new Node("A");
        final ABAProblemDetector detector = new ABAProblemDetector();
        final AtomicReference<Object> head;
        final ABAProblemDetector.AgentSlot slot;

        DeepStack() {
            c.next = d;
            b.next = c;
            a.next = b;
            head = erased(new AtomicReference<>(a));
            slot = detector.agentSlot(head);
        }

        /** Another thread takes the head away, points {@code b} at {@code bNext} and brings A back. */
        void bringBackOver(Node bNext) throws InterruptedException {
            onAnotherThread(() -> {
                swap(slot, head, a, b);
                b.next = bNext;
                swap(slot, head, b, a);
            });
        }
    }

    /**
     * #1326: a pop of two nodes installs {@code head.next.next}. A comes back over the same B, so
     * its own fields are as they were read, but B now leads to D and the swap puts the popped C
     * back on the stack.
     */
    @Test
    void underTheAgentASwapToWhatTheNextNodeNoLongerLeadsToIsTheABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        Node afterNext = ((Node) seen).next.next;
        stack.bringBackOver(stack.d);
        assertTrue(swap(stack.slot, stack.head, seen, afterNext), "the swap brings the popped C back");
        assertTrue(stack.detector.analyzeABA().toString().contains("expected A, set to C"),
            stack.detector.analyzeABA().toString());
    }

    @Test
    void underTheAgentASwapToWhatTheNextNodeStillLeadsToIsNotAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        Node afterNext = ((Node) seen).next.next;
        stack.bringBackOver(stack.c);
        assertTrue(swap(stack.slot, stack.head, seen, afterNext));
        assertFalse(stack.detector.analyzeABA().hasIssues(),
            "A leads to B leads to C, as the swap read: " + stack.detector.analyzeABA());
    }

    /** The deeper node changed, but the swap took the nearer one, which A still names. */
    @Test
    void underTheAgentAPopOfOneNodeIgnoresWhatChangedBehindTheNext() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        Node next = ((Node) seen).next;
        stack.bringBackOver(stack.d);
        assertTrue(swap(stack.slot, stack.head, seen, next));
        assertFalse(stack.detector.analyzeABA().hasIssues(),
            "A.next is still B, so popping A is right: " + stack.detector.analyzeABA());
    }

    /** B leads to C twice, and one of the two still does. */
    @Test
    void underTheAgentASwapWithOnePathLeftIsNotAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Node other = new Node("other");
        other.next = stack.c;
        stack.a.down = other;
        Object seen = stack.slot.get(stack.head);
        stack.bringBackOver(stack.d);
        assertTrue(swap(stack.slot, stack.head, seen, stack.c));
        assertFalse(stack.detector.analyzeABA().hasIssues(),
            "A.down.next is still C: " + stack.detector.analyzeABA());
    }

    /**
     * A push installs a node that points at the head it read. Nothing below that head matters to
     * it, so an A that came back over a different next, or whose C it reuses, is no hazard.
     */
    @Test
    void underTheAgentAPushOverAHeadThatCameBackIsNotAnABA() throws InterruptedException {
        DeepStack relinked = new DeepStack();
        Object seen = relinked.slot.get(relinked.head);
        onAnotherThread(() -> {
            swap(relinked.slot, relinked.head, relinked.a, relinked.b);
            relinked.a.next = relinked.d;
            swap(relinked.slot, relinked.head, relinked.b, relinked.a);
        });
        Node fresh = new Node("fresh");
        fresh.next = (Node) seen;
        assertTrue(swap(relinked.slot, relinked.head, seen, fresh));
        assertFalse(relinked.detector.analyzeABA().hasIssues(),
            "a push over A is right whatever A leads to: " + relinked.detector.analyzeABA());

        DeepStack reused = new DeepStack();
        Object head = reused.slot.get(reused.head);
        reused.bringBackOver(reused.d);
        reused.c.next = (Node) head;                                // C, popped by the other thread, pushed again
        assertTrue(swap(reused.slot, reused.head, head, reused.c));
        assertFalse(reused.detector.analyzeABA().hasIssues(),
            "C is pushed over A, not taken from behind it: " + reused.detector.analyzeABA());
    }

    /** The next node of a doubly linked list points back at the head; installing it is a pop, not a push. */
    @Test
    void underTheAgentAPopToANodeThatPointsBackAtTheHeadIsStillAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        stack.b.down = stack.a;                                     // B's link back to A
        Object seen = stack.slot.get(stack.head);
        Node next = ((Node) seen).next;
        onAnotherThread(() -> {
            swap(stack.slot, stack.head, stack.a, stack.c);
            stack.a.next = stack.c;
            swap(stack.slot, stack.head, stack.c, stack.a);
        });
        assertTrue(swap(stack.slot, stack.head, seen, next), "the swap brings the popped B back");
        assertTrue(stack.detector.analyzeABA().toString().contains("expected A, set to B"),
            stack.detector.analyzeABA().toString());
    }

    /** An object other nodes share, as a cluster an elected leader belongs to: not a link of the list. */
    private static final class Holder {
        Node last;
    }

    /**
     * What a field that is no link leads to is not where a swap takes its new value from: electing
     * the calling thread's own node is right whatever {@code holder.last} held before.
     */
    @Test
    void underTheAgentAnObjectFoundThroughAHolderIsNoPremise() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Node mine = new Node("mine");
        Holder cluster = new Holder();
        cluster.last = mine;
        stack.a.holder = cluster;
        Object seen = stack.slot.get(stack.head);
        onAnotherThread(() -> {
            swap(stack.slot, stack.head, stack.a, stack.b);
            cluster.last = null;
            swap(stack.slot, stack.head, stack.b, stack.a);
        });
        assertTrue(swap(stack.slot, stack.head, seen, mine));
        assertFalse(stack.detector.analyzeABA().hasIssues(), stack.detector.analyzeABA().toString());
    }

    /** A leaf node with no link and no other reference field. */
    private static class Leaf { }

    private static final class Skip extends Leaf {
        Leaf next;
        Leaf skip;
    }

    /** A still names the new value itself, through a field whose node leads nowhere. */
    @Test
    void underTheAgentASwapToWhatTheValueStillNamesIsNotAnABA() throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        Leaf leaf = new Leaf();
        Skip second = new Skip();
        second.next = leaf;
        Skip first = new Skip();
        first.next = second;
        first.skip = leaf;
        AtomicReference<Object> head = erased(new AtomicReference<>(first));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);
        Object seen = slot.get(head);
        onAnotherThread(() -> {
            swap(slot, head, first, second);
            second.next = null;
            swap(slot, head, second, first);
        });
        assertTrue(swap(slot, head, seen, first.skip));
        assertFalse(detector.analyzeABA().hasIssues(), "first.skip is as read: " + detector.analyzeABA());
    }

    /** A pushed node that took over the old target of the head's link is stale when that link moved. */
    @Test
    void underTheAgentAPushThatCopiedAMovedLinkIsAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        Node fresh = new Node("fresh");
        fresh.next = (Node) seen;
        fresh.down = ((Node) seen).next;                            // B, two below the new head
        onAnotherThread(() -> {
            swap(stack.slot, stack.head, stack.a, stack.b);
            stack.a.next = stack.d;
            swap(stack.slot, stack.head, stack.b, stack.a);
        });
        assertTrue(swap(stack.slot, stack.head, seen, fresh));
        assertTrue(stack.detector.analyzeABA().hasIssues(), "fresh.down is a node that left the stack");
    }

    /** Two nodes pushed at once, the first of them a reused C. */
    @Test
    void underTheAgentABatchPushedOverAHeadThatCameBackIsNotAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        stack.bringBackOver(stack.d);
        Node fresh = new Node("fresh");
        fresh.next = (Node) seen;
        stack.c.next = fresh;
        assertTrue(swap(stack.slot, stack.head, seen, stack.c));
        assertFalse(stack.detector.analyzeABA().hasIssues(), stack.detector.analyzeABA().toString());
    }

    /** In a ring C leads back to A at the read, so installing C is a pop of two, not a push. */
    @Test
    void underTheAgentAPopOfTwoInARingIsStillAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        stack.c.next = stack.a;
        Object seen = stack.slot.get(stack.head);
        Node afterNext = ((Node) seen).next.next;
        stack.bringBackOver(stack.d);
        assertTrue(swap(stack.slot, stack.head, seen, afterNext));
        assertTrue(stack.detector.analyzeABA().toString().contains("expected A, set to C"),
            stack.detector.analyzeABA().toString());
    }

    /** A push that carries a size computed from the head's is stale when that size changed. */
    @Test
    void underTheAgentAPushOverAHeadWhoseOtherStateChangedIsAnABA() throws InterruptedException {
        DeepStack stack = new DeepStack();
        Object seen = stack.slot.get(stack.head);
        Node fresh = new Node("fresh");
        fresh.next = (Node) seen;
        fresh.size = ((Node) seen).size + 1;
        onAnotherThread(() -> {
            swap(stack.slot, stack.head, stack.a, stack.b);
            stack.a.size = 7;
            swap(stack.slot, stack.head, stack.b, stack.a);
        });
        assertTrue(swap(stack.slot, stack.head, seen, fresh));
        assertTrue(stack.detector.analyzeABA().hasIssues(), "the new size was computed from the old one");
    }

    /** What an earlier read found behind its value says nothing about a later read of another. */
    @Test
    void underTheAgentALaterReadForgetsWhatTheEarlierOneFound() throws InterruptedException {
        DeepStack stack = new DeepStack();
        stack.slot.get(stack.head);                                 // A, two behind it C
        Node lone = new Node("lone");
        stack.slot.set(stack.head, lone);
        Object seen = stack.slot.get(stack.head);
        onAnotherThread(() -> {
            swap(stack.slot, stack.head, lone, stack.a);
            swap(stack.slot, stack.head, stack.a, lone);
        });
        assertTrue(swap(stack.slot, stack.head, seen, stack.c));
        assertFalse(stack.detector.analyzeABA().hasIssues(), stack.detector.analyzeABA().toString());
    }

    /** A value whose state cannot be compared is judged as before: it may have changed. */
    @Test
    void underTheAgentAValueWhoseStateCannotBeReadKeepsItsFinding() throws InterruptedException {
        for (Object value : List.of(new ArrayList<>(List.of("x")), new int[] {1}, new Basket(new ArrayList<>()))) {
            ABAProblemDetector detector = new ABAProblemDetector();
            AtomicReference<Object> ref = erased(new AtomicReference<>(value));
            ABAProblemDetector.AgentSlot slot = detector.agentSlot(ref);
            Object seen = slot.get(ref);
            onAnotherThread(() -> slot.set(ref, "elsewhere"));
            onAnotherThread(() -> slot.set(ref, value));
            assertTrue(swap(slot, ref, seen, "next"));
            assertTrue(detector.analyzeABA().hasIssues(),
                value.getClass().getSimpleName() + " may have changed while it was away");
        }
    }

    /** A record whose own fields are final but whose list is not: it can carry state. */
    record Basket(java.util.List<String> items) { }

    /** A class whose fields are all final and reach only values. */
    record Point(int x, int y) { }

    /** All-final, but one field reaches an object with a mutable field. */
    static final class Wrapper {
        final Node inner;

        Wrapper(Node inner) {
            this.inner = inner;
        }
    }

    /** {@return whether an A-B-A of {@code value} through the agent's view is reported} */
    private static boolean abaOfReported(Object value) throws InterruptedException {
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> state = erased(new AtomicReference<>(value));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(state);
        Object seen = slot.get(state);
        onAnotherThread(() -> slot.set(state, "elsewhere"));
        onAnotherThread(() -> slot.set(state, value));
        assertTrue(swap(slot, state, seen, "next"));
        return detector.analyzeABA().hasIssues();
    }

    @Test
    void underTheAgentAnImmutableValueThatReachesMutableStateIsAnABA() throws InterruptedException {
        assertTrue(abaOfReported(new Basket(new java.util.ArrayList<>(List.of("a")))),
                "the record is final throughout, but its list may have changed while it was away (#817)");
        assertTrue(abaOfReported(new Wrapper(new Node("n"))),
                "all-final, but its field reaches a node whose next is mutable");
    }

    @Test
    void underTheAgentAnImmutableValueThatReachesOnlyValuesIsNotAnABA() throws InterruptedException {
        assertFalse(abaOfReported(new Point(1, 2)), "nothing behind the point can change");
        assertFalse(abaOfReported(new Wrapper2("text")), "a final String reaches no state");
    }

    /** All-final, reaching only a String. */
    static final class Wrapper2 {
        final String text;

        Wrapper2(String text) {
            this.text = text;
        }
    }

    /**
     * #817: a finding the agent took inside each operation is graded apart from one recorded by
     * hand, whose record order is the caller's and can be the record of an A-B-A that never ran.
     */
    @Test
    void anAgentFindingIsGradedObservedAndARecordedOneAsserted() throws InterruptedException {
        ABAProblemDetector agent = new ABAProblemDetector();
        Node a = new Node("A");
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = agent.agentSlot(head);
        Object seen = slot.get(head);
        onAnotherThread(() -> slot.set(head, new Node("B")));
        onAnotherThread(() -> {
            a.next = new Node("X");                       // what makes the A-B-A one that hurts (#1325)
            slot.set(head, a);
        });
        assertTrue(swap(slot, head, seen, new Node("C")));
        List<GradedFindings.Grade> observed = DetectorTrust.clampToCap("ABAProblemDetector",
                ((GradedFindings) (Object) agent.analyzeABA()).grades());
        assertEquals(1, observed.size(), "one finding: " + observed);
        assertEquals(TrustTier.VERDICT, observed.get(0).tier(),
                "taken inside each operation, the finding is what ran, and its evidence class allows a verdict");
        assertEquals(DetectorTrust.Evidence.OBSERVED, observed.get(0).evidence());

        ABAProblemDetector recorded = new ABAProblemDetector();
        recorded.recordRead("head", "A");
        onAnotherThread(() -> {
            recorded.recordValueChange("head", "A", "B");
            recorded.recordValueChange("head", "B", "A");
        });
        recorded.recordCASAttempt("head", "A", "C", true, "A");
        List<GradedFindings.Grade> asserted = DetectorTrust.clampToCap("ABAProblemDetector",
                ((GradedFindings) (Object) recorded.analyzeABA()).grades());
        assertEquals(1, asserted.size(), "one finding: " + asserted);
        assertEquals(TrustTier.FACT, asserted.get(0).tier(),
                "a recorded history is the caller's order, which a toggle before the read also produces (#810)");
        assertEquals(DetectorTrust.Evidence.ASSERTED, asserted.get(0).evidence());
    }

    @Test
    void underTheAgentOnlyAnotherThreadsToggleAfterThisThreadsReadCounts() throws InterruptedException {
        Node a = new Node("A");
        Node b = new Node("B");

        ABAProblemDetector own = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = own.agentSlot(head);
        Object seen = slot.get(head);
        slot.set(head, b);                                // this thread's own toggle
        slot.set(head, a);
        assertTrue(swap(slot, head, seen, b));
        assertFalse(own.analyzeABA().hasIssues(), "a thread is not surprised by its own toggle");

        ABAProblemDetector nextRound = new ABAProblemDetector();
        AtomicReference<Object> head2 = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot2 = nextRound.agentSlot(head2);
        Object stale = slot2.get(head2);
        onAnotherThread(() -> {
            slot2.set(head2, b);
            slot2.set(head2, a);
        });
        nextRound.markInvocationStart();                  // the read belongs to the last round
        assertTrue(swap(slot2, head2, stale, b));
        assertFalse(nextRound.analyzeABA().hasIssues(), "a round start drops the premise (#810)");

        ABAProblemDetector failed = new ABAProblemDetector();
        AtomicReference<Object> head3 = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot3 = failed.agentSlot(head3);
        Object premise = slot3.get(head3);
        onAnotherThread(() -> {
            slot3.set(head3, b);
            a.next = b;                                   // so a swap judged by that read would be an A-B-A
            slot3.set(head3, a);
        });
        assertFalse(swap(slot3, head3, b, a), "a failed attempt swaps nothing ...");
        slot3.refused();
        assertTrue(swap(slot3, head3, premise, b));
        assertFalse(failed.analyzeABA().hasIssues(), "... and still uses up its premise");
    }

    @Test
    void underTheAgentASwapTriedAgainIsJudgedByTheReadBeforeTheFirstAttempt() throws InterruptedException {
        Node a = new Node("A");
        Node b = new Node("B");
        Node c = new Node("C");
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> head = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);
        Object seen = slot.get(head);
        onAnotherThread(() -> slot.set(head, b));
        assertFalse(swap(slot, head, seen, c), "the value had moved away");
        onAnotherThread(() -> {
            a.next = b;                                   // A comes back over a different node
            slot.set(head, a);
        });
        assertTrue(swap(slot, head, seen, c), "and was back when the hook tried again");
        assertTrue(detector.analyzeABA().hasIssues(), "one compare-and-set to the program, and an A-B-A");
    }

    @Test
    void underTheAgentEveryOperationIsTheAtomicsOwn() {
        Node a = new Node("A");
        Node b = new Node("B");
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> atomic = erased(new AtomicReference<>(a));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(atomic);
        assertSame(slot, detector.agentSlot(atomic), "one view per atomic");
        assertSame(a, slot.getAcquire(atomic));
        slot.lazySet(atomic, b);
        assertSame(b, atomic.get());
        slot.setRelease(atomic, a);
        assertSame(a, atomic.get());
        assertSame(a, slot.getAndSet(atomic, b));
        assertFalse(swap(slot, atomic, a, b));
        assertSame(b, atomic.get());
        detector.disable();
        assertNull(detector.agentSlot(atomic), "a disabled detector takes no records");
        detector.enable();
        detector.reset();
        assertNotSame(slot, detector.agentSlot(atomic), "reset forgets the atomics");
    }

    /** ConcurrentLinkedHashMap's drain status: every constant has a body, so its class is not an enum (#1600). */
    private enum DrainStatus {
        IDLE { @Override boolean shouldDrain() { return false; } },
        REQUIRED { @Override boolean shouldDrain() { return true; } },
        PROCESSING { @Override boolean shouldDrain() { return false; } };

        abstract boolean shouldDrain();
    }

    @Test
    void anEnumConstantWithABodyIsAValue() throws InterruptedException {
        assertFalse(DrainStatus.PROCESSING.getClass().isEnum(), "the premise of the test: a body makes a subclass");
        assertFalse(ABAProblemDetector.canCarryState(DrainStatus.PROCESSING),
            "an enum constant is one object for the life of the class, whatever its class");
        ABAProblemDetector detector = new ABAProblemDetector();
        AtomicReference<Object> status = erased(new AtomicReference<>(DrainStatus.PROCESSING));
        ABAProblemDetector.AgentSlot slot = detector.agentSlot(status);
        Object seen = slot.get(status);
        onAnotherThread(() -> slot.set(status, DrainStatus.IDLE));
        onAnotherThread(() -> slot.set(status, DrainStatus.PROCESSING));
        assertTrue(swap(slot, status, seen, DrainStatus.IDLE));
        assertFalse(detector.analyzeABA().hasIssues(),
            "PROCESSING came back as the same constant: " + detector.analyzeABA());
    }

    /** A store the calling thread makes to the atomic. */
    private interface Store {
        void store(ABAProblemDetector.AgentSlot slot, AtomicReference<Object> atomic, Object value);
    }

    /**
     * A thread that read A and then stored to the atomic itself has nothing stale to compare
     * against: its compare-and-set follows its own store (#1600). The control, the same history
     * without the thread's own stores, stays the finding.
     */
    @Test
    void underTheAgentAThreadsOwnStoreRetiresItsRead() throws InterruptedException {
        Map<String, Store> stores = new LinkedHashMap<>();
        stores.put("set", ABAProblemDetector.AgentSlot::set);
        stores.put("lazySet", ABAProblemDetector.AgentSlot::lazySet);
        stores.put("setRelease", ABAProblemDetector.AgentSlot::setRelease);
        stores.put("getAndSet", (slot, atomic, value) -> slot.getAndSet(atomic, value));
        stores.put("none (control)", null);
        for (Map.Entry<String, Store> each : stores.entrySet()) {
            Node b = new Node("B");
            Node a = new Node("A");
            ABAProblemDetector detector = new ABAProblemDetector();
            AtomicReference<Object> head = erased(new AtomicReference<>(a));
            ABAProblemDetector.AgentSlot slot = detector.agentSlot(head);

            Object seen = slot.get(head);
            onAnotherThread(() -> {
                slot.set(head, b);
                a.next = b;                                         // A changes while it is away
                slot.set(head, a);
            });
            Store own = each.getValue();
            if (own != null) {
                own.store(slot, head, b);
                own.store(slot, head, a);
            }
            assertTrue(swap(slot, head, seen, b));
            assertEquals(own == null, detector.analyzeABA().hasIssues(),
                each.getKey() + ": " + detector.analyzeABA());
        }
    }
}
