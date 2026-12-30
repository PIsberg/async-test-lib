package se.deversity.asynctest.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * What {@link NonAtomicConcurrentMapUpdateDetector} makes of the values, keys and calls at the edge of its rules.
 *
 * <p>A key or a value is the program's own object, so any question to it may throw, inside a woven call of the program.
 * The answer to a question that cannot be asked has to be the careful one, and never an exception. Pinned before the
 * class is split (#2333).
 */
class NonAtomicConcurrentMapUpdateEdgesTest {

    private final NonAtomicConcurrentMapUpdateDetector detector = new NonAtomicConcurrentMapUpdateDetector();
    private final Map<Object, Object> map = new ConcurrentHashMap<>();

    /** Compared by identity, as an object the program looks at only by reference is. */
    private static final class Thing {
    }

    private enum Colour { RED }

    // ---- two threads each miss a key and put a value of their own

    @Test
    @DisplayName("two values of one key that nobody can tell apart from their class are graded by what they hold")
    void fillsAreGradedByWhatTheyHold() throws InterruptedException {
        assertEquals(TrustTier.PROMPT, gradeOfFills(() -> new ArrayList<>(things(1))), "one object each, by identity");
        assertEquals(TrustTier.PROMPT, gradeOfFills(() -> new ArrayList<>(things(6))), "more elements than it reads");
        assertEquals(TrustTier.PROMPT, gradeOfFills(() -> {
            List<Object> withNull = new ArrayList<>(things(1));
            withNull.add(0, null);
            return withNull;
        }), "a null element is no value either");
        assertEquals(TrustTier.PROMPT, gradeOfFills(() -> mapOf(new Thing(), new Thing())), "identities, both sides");
        int[] next = {0};
        assertEquals(TrustTier.VERDICT, gradeOfFills(() -> mapOf(new Thing(), "value-" + next[0]++)), "two values");
        assertEquals(TrustTier.VERDICT, gradeOfFills(() -> mapOf("key-" + next[0]++, new Thing())), "two keys");
    }

    @Test
    @DisplayName("a value that cannot be read keeps the higher grade, and the put it is in goes on")
    void unreadableFills() throws InterruptedException {
        assertEquals(TrustTier.VERDICT, gradeOfFills(() -> Collections.unmodifiableList(new AbstractList<>() {
            @Override
            public Object get(int index) {
                return this;
            }

            @Override
            public int size() {
                throw new IllegalStateException("no size");
            }
        })), "its size is how a later change is seen");
        assertEquals(TrustTier.VERDICT, gradeOfFills(() -> Collections.unmodifiableList(new AbstractList<>() {
            @Override
            public Object get(int index) {
                throw new IllegalStateException("no element");
            }

            @Override
            public int size() {
                return 1;
            }
        })), "what it holds may be a value");
    }

    private TrustTier gradeOfFills(Supplier<Object> value) throws InterruptedException {
        var d = new NonAtomicConcurrentMapUpdateDetector();
        for (int i = 0; i < 2; i++) {
            on("filler-" + i, () -> {
                d.agentCheck(map, "key", true, true);
                d.agentAct(map, "key", value.get(), false);
            });
        }
        var report = d.analyze();
        assertEquals(1, report.grades().size(), report.toString());
        return report.grades().get(0).tier();
    }

    // ---- what is no check-then-act

    @Test
    @DisplayName("a call without a map, a key or a collection is no event")
    void nullsAreNoEvents() {
        for (boolean something : new boolean[] {false, true}) {
            if (something) {
                detector.agentSizeCheck(map, true);
                detector.agentValueSeen(map, "key", new ArrayList<>());
                detector.recordCheckThenAct(new ConcurrentHashMap<>(), "key", null, Thread.currentThread());
            }
            detector.agentCheck(null, "key", true, true);
            detector.agentAct(null, "key", "value", false);
            detector.agentSizeCheck(null, true);
            detector.agentValueSeen(null, "key", new ArrayList<>());
            detector.agentValueSeen(map, "key", "no collection");
            detector.agentElementAdding(null, "element");
            detector.agentElementsAdding(null, List.of("element"));
            detector.agentElementsAdding(new ArrayList<>(), null);
            assertEquals(-1, detector.agentEmptinessChecking(null));
            assertEquals(-1, detector.agentEmptinessChecking(new ArrayList<>()), "a collection of no map");
            detector.agentEmptinessSeen(null, true, 0);
            detector.agentEmptinessSeen(new ArrayList<>(), true, -1);
            detector.agentValueUnlinked(map, "key", "no collection", List.of(), 1);
            detector.agentValueUnlinked(map, "key", new ArrayList<>(), "no collection", 1);
            detector.agentValueUnlinked(map, "key", new ArrayList<>(), List.of(), -1);
            detector.agentClaim(map, null, true, 0);
        }

        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    @Test
    @DisplayName("a check in the round before decides nothing in this one")
    void aCheckOfTheRoundBefore() throws InterruptedException {
        var scope = new SelfGuard.Scope();
        scope.markInvocationStart();
        for (int i = 0; i < 2; i++) {
            on("worker-" + i, boundTo(scope, () -> {
                detector.agentCheck(map, "key", true, true);
                detector.agentSizeCheck(map, true);
                scope.markInvocationStart();
                detector.agentAct(map, "key", new Thing(), false);
                detector.agentCheck(map, "other", true, true);
                scope.markInvocationStart();
                detector.agentPutIfAbsent(map, "other", new Thing(), new Thing());
            }));
        }

        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    @Test
    @DisplayName("a refused putIfAbsent of the present value, the key or a constant built nothing for nothing")
    void refusedWithoutALoss() {
        Object built = new Thing();
        for (Object[] put : new Object[][] {{built, built}, {"key", new Thing()}, {1, 2}, {'a', 'b'}, {true, false},
                {Colour.RED, new Thing()}, {built, null}}) {
            detector.agentCheck(map, "key", true, true);
            detector.agentPutIfAbsent(map, "key", put[0], put[1]);
        }

        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    @Test
    @DisplayName("a check is settled only by the map and key it asked about")
    void settlingAnotherCheck() throws InterruptedException {
        for (int i = 0; i < 2; i++) {
            on("worker-" + i, () -> {
                detector.agentCheck(map, "key", true, false);
                detector.agentCheckSettled(new ConcurrentHashMap<>(), "key");
                detector.agentCheckSettled(map, "other");
                detector.agentAct(map, "key", null, true);
            });
        }
        String text = detector.analyze().toString();

        assertTrue(text.contains("containsKey-then-remove"), text);

        var settled = new NonAtomicConcurrentMapUpdateDetector();
        for (int i = 0; i < 2; i++) {
            on("settled-" + i, () -> {
                settled.agentCheck(map, "key", true, false);
                settled.agentCheckSettled(map, "key");
                settled.agentAct(map, "key", null, true);
            });
        }
        assertFalse(settled.analyze().hasIssues(), settled.analyze().toString());
    }

    @Test
    @DisplayName("an update recorded without a name is called a check-then-act")
    void anUnnamedOperation() throws InterruptedException {
        ConcurrentHashMap<Object, Object> recorded = new ConcurrentHashMap<>();
        for (int i = 0; i < 2; i++) {
            on("worker-" + i, () -> detector.recordCheckThenAct(recorded, "key", null, Thread.currentThread()));
        }

        assertTrue(detector.analyze().toString().contains("check-then-act"), detector.analyze().toString());
    }

    // ---- a member added to a collection that is then unlinked from its map

    @Test
    @DisplayName("a key whose equals or hashCode throws makes the unlink unjudged, not a failure")
    void unreadableKeys() throws InterruptedException {
        Object unequal = new Object() {
            @Override
            public boolean equals(Object other) {
                throw new IllegalStateException("no equals");
            }

            @Override
            public int hashCode() {
                return 1;
            }
        };
        Object unhashable = new Object() {
            @Override
            public boolean equals(Object other) {
                return this == other;
            }

            @Override
            public int hashCode() {
                throw new IllegalStateException("no hashCode");
            }
        };
        loseAMember(unequal, new Thing(), "member");
        assertFalse(detector.analyze().hasIssues(), "whether it is the key read under is unknown");

        Set<Object> members = ConcurrentHashMap.newKeySet();
        on("joiner", () -> {
            detector.agentValueSeen(map, unhashable, members);
            detector.agentElementAdding(members, "member");
            detector.agentClaim(map, unhashable, true, 0);
        });
        assertFalse(detector.analyze().hasIssues(), "neither the add nor the claim can be told by its key");
    }

    @Test
    @DisplayName("a member whose equals throws counts as one already counted")
    void aMemberThatCannotBeCompared() throws InterruptedException {
        Set<Object> members = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (String joiner : List.of("first", "second")) {
            on(joiner, () -> detector.agentValueSeen(map, "room", members));
        }
        long started = detector.agentRemovalStarts();
        for (String joiner : List.of("first", "second")) {
            on(joiner, () -> {
                detector.agentValueSeen(map, "room", members);
                Object member = new Object() {
                    @Override
                    public boolean equals(Object other) {
                        throw new IllegalStateException("no equals");
                    }

                    @Override
                    public int hashCode() {
                        return 1;
                    }

                    @Override
                    public String toString() {
                        return "a member";
                    }
                };
                detector.agentElementAdding(members, member);
                members.add(member);
                detector.agentValueSeen(map, "room", members);
            });
        }
        on("leaver", () -> detector.agentValueUnlinked(map, "room", members, List.of(), started));
        String text = detector.analyze().toString();

        assertTrue(text.contains("1 member(s) lost"), "two that may be equal are one loss: " + text);
    }

    @Test
    @DisplayName("adding no elements, or elements that cannot be read, is no add")
    void elementsThatAreNone() throws InterruptedException {
        Set<Object> members = ConcurrentHashMap.newKeySet();
        members.add("member");
        Collection<Object> unreadable = new java.util.AbstractCollection<>() {
            @Override
            public Iterator<Object> iterator() {
                throw new IllegalStateException("no iterator");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        on("joiner", () -> detector.agentValueSeen(map, "room", members));
        long started = detector.agentRemovalStarts();
        on("joiner", () -> {
            detector.agentElementsAdding(members, List.of());
            detector.agentElementsAdding(members, unreadable);
            detector.agentValueSeen(map, "room", members);
        });
        on("leaver", () -> detector.agentValueUnlinked(map, "room", members, List.of(), started));

        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
    }

    @Test
    @DisplayName("past its cap of threads per collection a further one is not followed")
    void moreThreadsThanItFollows() throws InterruptedException {
        Set<Object> members = ConcurrentHashMap.newKeySet();
        List<Thread> kept = new ArrayList<>();
        for (int i = 0; i < NonAtomicConcurrentMapUpdateDetector.MAX_MARKS; i++) {
            Thread reader = new Thread(() -> detector.agentValueSeen(map, "room", members), "reader-" + i);
            kept.add(reader); // a mark is by thread, and lives as long as it
            reader.start();
            reader.join();
        }
        long started = detector.agentRemovalStarts();
        on("one-too-many", () -> {
            detector.agentValueSeen(map, "room", members);
            detector.agentElementAdding(members, "member");
            members.add("member");
            detector.agentValueSeen(map, "room", members);
            detector.agentEmptinessSeen(members, true, detector.agentEmptinessChecking(members));
            detector.agentEmptinessSeen(members, false, 0);
        });
        on("leaver", () -> detector.agentValueUnlinked(map, "room", members, List.of(), started));

        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());
        assertEquals(NonAtomicConcurrentMapUpdateDetector.MAX_MARKS, kept.size());
    }

    private void loseAMember(Object readUnder, Object removedUnder, Object member) throws InterruptedException {
        Set<Object> members = ConcurrentHashMap.newKeySet();
        on("joiner", () -> detector.agentValueSeen(map, readUnder, members));
        long started = detector.agentRemovalStarts();
        on("joiner", () -> {
            detector.agentValueSeen(map, readUnder, members);
            detector.agentElementAdding(members, member);
            members.add(member);
            detector.agentValueSeen(map, readUnder, members);
        });
        on("leaver", () -> detector.agentValueUnlinked(map, removedUnder, members, List.of(), started));
    }

    // ---- a conditional removal answered with success more often than there were entries

    @Test
    @DisplayName("a remover without a name is named by its id")
    void anUnnamedRemover() throws InterruptedException {
        detector.agentClaim(map, "job", false, 0);
        long[] id = {0};
        on("", () -> {
            id[0] = Thread.currentThread().threadId();
            for (int i = 0; i < 3; i++) {
                detector.agentClaim(map, "job", true, 0);
            }
        });

        assertTrue(detector.analyze().toString().contains("#" + id[0]), detector.analyze().toString());
    }

    @Test
    @DisplayName("past its caps on maps and keys a further one is not counted")
    void moreClaimsThanItFollows() {
        for (int i = 0; i < NonAtomicConcurrentMapUpdateDetector.MAX_CLAIM_KEYS; i++) {
            detector.agentClaim(map, i, false, 0);
        }
        claimTooOften(map, "one key too many");
        List<Map<Object, Object>> kept = new ArrayList<>(); // held weakly by the detector
        for (int i = 1; i < NonAtomicConcurrentMapUpdateDetector.MAX_CLAIM_MAPS; i++) {
            Map<Object, Object> another = new ConcurrentHashMap<>();
            kept.add(another);
            detector.agentClaim(another, "job", false, 0);
        }
        Map<Object, Object> oneTooMany = new ConcurrentHashMap<>();
        claimTooOften(oneTooMany, "job");
        assertFalse(detector.analyze().hasIssues(), detector.analyze().toString());

        claimTooOften(kept.get(0), "job");
        assertTrue(detector.analyze().hasIssues(), "one it follows is judged, in a round not judged yet");
    }

    private void claimTooOften(Map<Object, Object> claimed, Object key) {
        detector.agentClaim(claimed, key, false, 1);
        for (int i = 0; i < 3; i++) {
            detector.agentClaim(claimed, key, true, 1);
        }
    }

    private static List<Object> things(int count) {
        List<Object> things = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            things.add(new Thing());
        }
        return things;
    }

    private static Map<Object, Object> mapOf(Object key, Object value) {
        Map<Object, Object> one = new HashMap<>();
        one.put(key, value);
        return one;
    }

    private static Runnable boundTo(SelfGuard.Scope scope, Runnable body) {
        return () -> {
            SelfGuard.Scope.bind(scope);
            try {
                body.run();
            } finally {
                SelfGuard.Scope.unbind();
            }
        };
    }

    private static void on(String name, Runnable body) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) { // NOPMD - rethrown on the test's thread
                failure.set(e);
            }
        }, name);
        thread.start();
        thread.join();
        assertNull(failure.get(), () -> name + " failed: " + failure.get());
    }
}
