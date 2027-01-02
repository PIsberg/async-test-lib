package se.deversity.asynctest;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicMarkableReference;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.AtomicStampedReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a call that asks without waiting orders: everything before what it was told of, and no more. The hooks are
 * called directly, as the woven call sites do; the agent's {@code PollOrderWeavingTest} drives the woven calls.
 */
class PollOrderTest {

    private static final class Box {
        int value;
    }

    /**
     * One thread writes a box and does {@code tell}; when it has ended, a second does {@code ask}, which must say
     * yes, and updates the box. Nothing tells the model of the threads' lifecycle, so the two calls are the only
     * edge there is.
     */
    private static boolean reported(Consumer<Box> tell, BooleanSupplier ask) throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        run(failed, () -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            tell.accept(box);
        });
        run(failed, () -> {
            assertTrue(ask.getAsBoolean(), "the other thread is through, so the answer is yes");
            detector.recordFieldRead(box, "value");
            box.value++;
            detector.recordFieldWrite(box, "value");
        });
        if (failed.get() != null) {
            throw new AssertionError("a thread failed, so nothing was measured", failed.get());
        }
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static void run(AtomicReference<Throwable> failed, Runnable body) throws InterruptedException {
        Thread thread = new Thread(body);
        thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
        thread.start();
        thread.join();
    }

    /** An equal key that is another object, as one read from a request is. */
    private static String equalTo(String key) {
        return new String(key.toCharArray());
    }

    @Test
    @DisplayName("a containsKey that found the key is ordered after the store of that key, not of another")
    void aKeyFoundIsOrderedAfterItsStore() throws InterruptedException {
        Map<Object, Object> found = new ConcurrentHashMap<>();
        assertFalse(reported(box -> AgentCollectionHooks.mapPut(found, "k", "v"),
                () -> AgentCollectionHooks.mapContainsKey(found, equalTo("k"))));

        Map<Object, Object> unwoven = new ConcurrentHashMap<>();
        assertTrue(reported(box -> unwoven.put("k", "v"),
                () -> AgentCollectionHooks.mapContainsKey(unwoven, "k")), "nothing told the model of the store");

        Map<Object, Object> another = new ConcurrentHashMap<>(Map.of("there", "already"));
        assertTrue(reported(box -> AgentCollectionHooks.mapPut(another, "k", "v"),
                () -> AgentCollectionHooks.mapContainsKey(another, "there")), "the key found was not the one stored");
    }

    @Test
    @DisplayName("a map without slots orders a containsKey by the key itself, when no other code can share it")
    void aKeyFoundInAMapWithoutSlots() throws InterruptedException {
        Map<Object, Object> own = new ConcurrentSkipListMap<>((a, b) -> 0);
        AtomicReference<Object> key = new AtomicReference<>();
        assertFalse(reported(box -> {
            key.setPlain(box);
            AgentCollectionHooks.mapPut(own, box, "v");
        }, () -> AgentCollectionHooks.mapContainsKey(own, key.getPlain())));
    }

    @Test
    @DisplayName("an element found in a concurrent set or list is ordered after the add that put it there")
    void anElementFoundIsOrderedAfterItsAdd() throws InterruptedException {
        Set<Object> keys = ConcurrentHashMap.newKeySet();
        assertFalse(reported(box -> AgentCollectionHooks.collectionAdd(keys, "k"),
                () -> AgentCollectionHooks.collectionContains(keys, equalTo("k"))));
        assertTrue(reported(box -> AgentCollectionHooks.collectionAdd(keys, "another"),
                () -> AgentCollectionHooks.collectionContains(keys, "k")), "the element found was not the one added");

        Map<Object, Object> map = new ConcurrentHashMap<>();
        assertFalse(reported(box -> AgentCollectionHooks.mapPut(map, "k", "v"),
                () -> AgentCollectionHooks.collectionContains(map.keySet(), "k")), "a map's keys are such a set");

        AtomicReference<Object> element = new AtomicReference<>();
        List<Object> list = new CopyOnWriteArrayList<>();
        assertFalse(reported(box -> {
            element.setPlain(box);
            AgentCollectionHooks.collectionAdd(list, box);
        }, () -> AgentCollectionHooks.collectionContains(list, element.getPlain())));
    }

    @Test
    @DisplayName("a constant found in one collection says nothing of whoever added it to another")
    void aSharedConstantOrdersNothing() throws InterruptedException {
        Set<Object> mine = ConcurrentHashMap.newKeySet();
        mine.add("done");
        Set<Object> other = ConcurrentHashMap.newKeySet();
        assertTrue(reported(box -> AgentCollectionHooks.collectionAdd(other, "done"),
                () -> AgentCollectionHooks.collectionContains(mine, "done")));

        Set<Object> copied = new CopyOnWriteArraySet<>(List.of("done"));
        Set<Object> elsewhere = new CopyOnWriteArraySet<>();
        assertTrue(reported(box -> AgentCollectionHooks.collectionAdd(elsewhere, "done"),
                () -> AgentCollectionHooks.collectionContains(copied, "done")));
    }

    @Test
    @DisplayName("an add a concurrent set refused is ordered after the add of the equal element, and publishes nothing")
    void aRefusedAddFoundTheOther() throws InterruptedException {
        Set<Object> claims = ConcurrentHashMap.newKeySet();
        assertFalse(reported(box -> AgentCollectionHooks.collectionAdd(claims, "k"),
                () -> !AgentCollectionHooks.collectionAdd(claims, equalTo("k"))));

        Set<Object> claimed = ConcurrentHashMap.newKeySet();
        claimed.add("k");
        assertTrue(reported(box -> AgentCollectionHooks.collectionAdd(claimed, "k"),
                () -> AgentCollectionHooks.collectionContains(claimed, "k")), "the add stored nothing");
    }

    @Test
    @DisplayName("an element found in a plain set without a lock orders nothing")
    void aPlainSetOrdersNothing() throws InterruptedException {
        Set<Object> plain = new HashSet<>();
        AtomicReference<Object> element = new AtomicReference<>();
        assertTrue(reported(box -> {
            element.setPlain(box);
            AgentCollectionHooks.collectionAdd(plain, box);
        }, () -> AgentCollectionHooks.collectionContains(plain, element.getPlain())));
    }

    @Test
    @DisplayName("a latch's count orders whoever finds it zero, and nobody who finds it above")
    void onlyAZeroCountOrders() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.countDown(done),
                () -> AgentConcurrencyUtilHooks.getCount(done) == 0));

        CountDownLatch halfDone = new CountDownLatch(2);
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.countDown(halfDone),
                () -> AgentConcurrencyUtilHooks.getCount(halfDone) == 1));
    }

    @Test
    @DisplayName("a phase read is ordered after the arrivals of the phases before it, not after those of its own")
    void aPhaseReadIsOrderedAfterThePhasesBefore() throws InterruptedException {
        for (int later = 0; later < 3; later++) {
            Phaser phaser = new Phaser(1);
            int unrelated = later;
            assertFalse(reported(box -> {
                AgentConcurrencyUtilHooks.arrive(phaser);
            }, () -> {
                for (int i = 0; i < unrelated; i++) {
                    phaser.arrive(); // unwoven, so it says nothing
                }
                return AgentConcurrencyUtilHooks.getPhase(phaser) == unrelated + 1;
            }), later + " phases later");
        }

        Phaser both = new Phaser(2);
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.arrive(both),
                () -> AgentConcurrencyUtilHooks.getPhase(both) == 0), "the phase it arrived in has not completed");
    }

    /** A phaser of one party, in which another arrival completes the phase just before this thread's own lands. */
    private static final class ArrivedTwice extends Phaser {
        ArrivedTwice() {
            super(1);
        }

        @Override
        public int arrive() {
            super.arrive();
            return super.arrive();
        }

        @Override
        public int arriveAndDeregister() {
            super.arrive();
            return super.arriveAndDeregister();
        }

        @Override
        public int arriveAndAwaitAdvance() {
            super.arrive();
            return super.arriveAndAwaitAdvance();
        }
    }

    /** Waits for the first phase, which is over in every case here, so the call only reads that it is. */
    private static boolean waitedOutTheFirstPhase(Phaser phaser) {
        AgentConcurrencyUtilHooks.awaitAdvance(phaser, 0);
        return true;
    }

    @Test
    @DisplayName("an arrival orders whoever waits for its phase, unless it was refused, came a phase late or found the phaser ended")
    void onlyAnArrivalInThePhaseOrders() throws InterruptedException {
        Map<String, ToIntFunction<Phaser>> arrivals = Map.of(
                "arrive", AgentConcurrencyUtilHooks::arrive,
                "arriveAndDeregister", AgentConcurrencyUtilHooks::arriveAndDeregister,
                "arriveAndAwaitAdvance", AgentConcurrencyUtilHooks::arriveAndAwaitAdvance);
        for (Map.Entry<String, ToIntFunction<Phaser>> arrival : arrivals.entrySet()) {
            String how = arrival.getKey();
            ToIntFunction<Phaser> arrive = arrival.getValue();

            Phaser counted = new Phaser(1);
            assertFalse(reported(box -> arrive.applyAsInt(counted), () -> waitedOutTheFirstPhase(counted)), how);

            Phaser overtaken = new ArrivedTwice();
            assertTrue(reported(box -> arrive.applyAsInt(overtaken), () -> waitedOutTheFirstPhase(overtaken)),
                    how + " landed in the second phase, and the reader waited for the first");

            Phaser unregistered = new Phaser();
            assertTrue(reported(box -> {
                assertThrows(IllegalStateException.class, () -> arrive.applyAsInt(unregistered));
                unregistered.register();
                unregistered.arrive(); // off the hooks: what ends the phase is not the refused arrival
            }, () -> waitedOutTheFirstPhase(unregistered)), how + " was refused: there was no party to arrive");

            Phaser ended = new Phaser(1);
            ended.forceTermination();
            assertTrue(reported(box -> assertTrue(arrive.applyAsInt(ended) < 0, how), () -> waitedOutTheFirstPhase(ended)),
                    how + " found the phaser ended, and no phase was completed");
        }
    }

    /** {@return what {@code call} answers} For the calls that may throw a checked exception, and here do not. */
    private static <T> T answer(Callable<T> call) {
        try {
            return call.call();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("an interruptible wait for a phase orders as a plain one does, and one that timed out orders nothing")
    void anInterruptibleWaitForAPhaseOrders() throws InterruptedException {
        Phaser plain = new Phaser(1);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.arrive(plain),
                () -> answer(() -> AgentConcurrencyUtilHooks.awaitAdvanceInterruptibly(plain, 0)) == 1));

        Phaser timed = new Phaser(1);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.arrive(timed),
                () -> answer(() -> AgentConcurrencyUtilHooks.awaitAdvanceInterruptibly(timed, 0, 30, TimeUnit.SECONDS)) == 1));

        Phaser unfinished = new Phaser(2);
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.arrive(unfinished), () -> {
            assertThrows(TimeoutException.class,
                    () -> AgentConcurrencyUtilHooks.awaitAdvanceInterruptibly(unfinished, 0, 1, TimeUnit.MILLISECONDS));
            return true;
        }), "the other party never arrived, so the phase is not over");
    }

    /** The reads in {@code asks} come after what {@code tell} did to the future, which {@code unseen} does off the hooks. */
    private static void assertOrdersItsReader(Consumer<CompletableFuture<Object>> tell, Consumer<CompletableFuture<Object>> unseen,
                                              Map<String, Predicate<CompletableFuture<Object>>> asks) throws InterruptedException {
        for (Map.Entry<String, Predicate<CompletableFuture<Object>>> ask : asks.entrySet()) {
            CompletableFuture<Object> told = new CompletableFuture<>();
            assertFalse(reported(box -> tell.accept(told), () -> ask.getValue().test(told)), ask.getKey());
            CompletableFuture<Object> untold = new CompletableFuture<>();
            assertTrue(reported(box -> unseen.accept(untold), () -> ask.getValue().test(untold)),
                    ask.getKey() + " where nothing told the model who made the future done");
        }
    }

    @Test
    @DisplayName("whoever reads how a future ended, without waiting for it, comes after the thread that ended it, also when the read throws")
    void aReadOfHowAFutureEndedOrders() throws InterruptedException {
        assertOrdersItsReader(future -> AgentConcurrencyUtilHooks.complete(future, "v"), future -> future.complete("v"), Map.of(
                "resultNow", future -> "v".equals(AgentConcurrencyUtilHooks.resultNow(future)),
                "state", future -> AgentConcurrencyUtilHooks.state(future) == Future.State.SUCCESS,
                "getNow", future -> "v".equals(AgentConcurrencyUtilHooks.getNow(future, "absent"))));

        IOException failure = new IOException("gone");
        assertOrdersItsReader(future -> AgentConcurrencyUtilHooks.completeExceptionally(future, failure),
                future -> future.completeExceptionally(failure), Map.of(
                        "exceptionNow", future -> AgentConcurrencyUtilHooks.exceptionNow(future) == failure,
                        "isCompletedExceptionally", AgentConcurrencyUtilHooks::isCompletedExceptionally,
                        "getNow of a failed one", future -> failure == assertThrows(CompletionException.class,
                                () -> AgentConcurrencyUtilHooks.getNow(future, "absent")).getCause()));

        assertOrdersItsReader(future -> AgentConcurrencyUtilHooks.cancel(future, false), future -> future.cancel(false), Map.of(
                "getNow of a cancelled one", future -> assertThrows(CancellationException.class,
                        () -> AgentConcurrencyUtilHooks.getNow(future, "absent")) != null));

        CompletableFuture<Object> running = new CompletableFuture<>();
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.complete(new CompletableFuture<>(), "another"),
                () -> "absent".equals(AgentConcurrencyUtilHooks.getNow(running, "absent"))
                        && AgentConcurrencyUtilHooks.state(running) == Future.State.RUNNING), "nobody has ended it");
    }

    @Test
    @DisplayName("a phaser found terminated is ordered after the phase that ended it, not after one it was forced out of")
    void onlyACompletedPhaseOrdersATermination() throws InterruptedException {
        Phaser ended = new Phaser(1);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.arriveAndDeregister(ended),
                () -> AgentConcurrencyUtilHooks.isTerminated(ended)));
        Phaser read = new Phaser(1);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.arriveAndDeregister(read),
                () -> AgentConcurrencyUtilHooks.getPhase(read) < 0));

        Phaser forced = new Phaser(2);
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.arrive(forced), () -> {
            forced.forceTermination();
            return AgentConcurrencyUtilHooks.isTerminated(forced);
        }));
    }

    @Test
    @DisplayName("a thread found terminated is ordered before whoever asked, and one still running is not")
    void onlyATerminatedThreadOrders() throws InterruptedException {
        RaceConditionDetector detector = new RaceConditionDetector();
        Box box = new Box();
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread child = new Thread(() -> {
            box.value = 1;
            detector.recordFieldWrite(box, "value");
            written.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertEquals(Thread.State.NEW, AgentThreadHooks.threadGetState(child));
        child.start();
        written.await();
        Thread.State running = AgentThreadHooks.threadGetState(child);
        // Any state of a thread that has not ended: on its way to the latch it may wait for a lock of the JVM's own.
        assertNotEquals(Thread.State.TERMINATED, running);
        detector.recordFieldRead(box, "value");
        release.countDown();
        child.join();
        assertTrue(detector.analyzeRaceConditions().hasIssues(), "the read came before any end the model was told of");

        AtomicReference<Thread> writer = new AtomicReference<>();
        assertFalse(reported(told -> writer.setPlain(Thread.currentThread()),
                () -> AgentThreadHooks.threadGetState(writer.getPlain()) == Thread.State.TERMINATED));
    }

    @Test
    @DisplayName("a stage converted to a future, or a future to a minimal stage, still names what completes it")
    void aConvertedStageNamesWhatCompletesIt() throws InterruptedException {
        CompletableFuture<Object> root = new CompletableFuture<>();
        CompletionStage<Object> minimal = AgentConcurrencyUtilHooks.minimalCompletionStage(root);
        CompletableFuture<Object> converted = AgentConcurrencyUtilHooks.toCompletableFuture(minimal);
        assertNotSame(root, converted);
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.complete(root, "done"),
                () -> AgentConcurrencyUtilHooks.isDone(converted)));

        CompletableFuture<Object> late = new CompletableFuture<>();
        CompletableFuture<Object> byHand = AgentConcurrencyUtilHooks.toCompletableFuture(
                AgentConcurrencyUtilHooks.minimalCompletionStage(late));
        AgentConcurrencyUtilHooks.complete(byHand, "by hand");
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.complete(late, "too late"),
                () -> AgentConcurrencyUtilHooks.isDone(byHand)), "what it was converted from did not complete it");
    }

    /** Completes its copies itself, not when it is done. */
    private static final class CopiesItsOwnWay extends CompletableFuture<Object> {
        final CompletableFuture<Object> ownCopy = new CompletableFuture<>();

        @Override
        public CompletableFuture<Object> copy() {
            return ownCopy;
        }

        @Override
        public CompletionStage<Object> minimalCompletionStage() {
            return ownCopy;
        }
    }

    @Test
    @DisplayName("a copy made by a class of the program's own is ordered by what completed that, not by the original")
    void aCopyOfTheProgramsOwn() throws InterruptedException {
        for (boolean minimal : new boolean[] {true, false}) {
            CopiesItsOwnWay future = new CopiesItsOwnWay();
            CompletionStage<Object> copy = minimal ? AgentConcurrencyUtilHooks.minimalCompletionStage(future)
                    : AgentConcurrencyUtilHooks.copy(future);
            assertSame(future.ownCopy, copy);
            future.ownCopy.complete("by the class");
            assertTrue(reported(box -> AgentConcurrencyUtilHooks.complete(future, "the original"),
                    () -> AgentConcurrencyUtilHooks.isDone(future.ownCopy)), "minimal " + minimal);
        }
    }

    @Test
    @DisplayName("a no orders nothing: a key put and removed again, a swap or a mark that was refused")
    void aNoOrdersNothing() throws InterruptedException {
        Map<Object, Object> map = new ConcurrentHashMap<>();
        assertTrue(reported(box -> {
            AgentCollectionHooks.mapPut(map, "k", "v");
            map.remove("k");
        }, () -> !AgentCollectionHooks.mapContainsKey(map, "k")));

        Object node = new Object();
        AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, false);
        assertTrue(reported(box -> assertFalse(
                        TelemetryRegistry.compareAndSetMarkableReference(marked, null, node, false, false)),
                () -> !TelemetryRegistry.isMarkedMarkableReference(marked)));
        assertTrue(reported(box -> assertFalse(TelemetryRegistry.attemptMarkMarkableReference(marked, null, false)),
                () -> TelemetryRegistry.getReferenceMarkableReference(marked) == node));
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(node, 1);
        assertTrue(reported(box -> assertFalse(
                        TelemetryRegistry.compareAndSetStampedReference(stamped, null, node, 1, 1)),
                () -> TelemetryRegistry.getStampStampedReference(stamped) == 1));
        assertTrue(reported(box -> assertFalse(TelemetryRegistry.attemptStampStampedReference(stamped, null, 1)),
                () -> TelemetryRegistry.getStampStampedReference(stamped) == 1));
    }

    @Test
    @DisplayName("a mark or a stamp read orders its reader after the store that left it, however that was made")
    void aMarkOrdersItsReader() throws InterruptedException {
        for (int store = 0; store < 3; store++) {
            for (int read = 0; read < 3; read++) {
                int how = store;
                int asked = read;
                for (Object node : new Object[] {new Object(), null}) {
                    AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, false);
                    assertFalse(reported(box -> {
                        switch (how) {
                            case 0 -> TelemetryRegistry.setMarkableReference(marked, node, true);
                            case 1 -> assertTrue(TelemetryRegistry.attemptMarkMarkableReference(marked, node, true));
                            default -> assertTrue(TelemetryRegistry.compareAndSetMarkableReference(marked, node, node,
                                    false, true));
                        }
                    }, () -> switch (asked) {
                        case 0 -> TelemetryRegistry.isMarkedMarkableReference(marked);
                        case 1 -> TelemetryRegistry.getReferenceMarkableReference(marked) == node;
                        default -> TelemetryRegistry.getMarkableReference(marked, new boolean[1]) == node;
                    }), "marked, store " + how + ", read " + asked + ", " + node);

                    AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(node, 0);
                    assertFalse(reported(box -> {
                        switch (how) {
                            case 0 -> TelemetryRegistry.setStampedReference(stamped, node, 7);
                            case 1 -> assertTrue(TelemetryRegistry.attemptStampStampedReference(stamped, node, 7));
                            default -> assertTrue(TelemetryRegistry.compareAndSetStampedReference(stamped, node, node,
                                    0, 7));
                        }
                    }, () -> switch (asked) {
                        case 0 -> TelemetryRegistry.getStampStampedReference(stamped) == 7;
                        case 1 -> TelemetryRegistry.getReferenceStampedReference(stamped) == node;
                        default -> TelemetryRegistry.getStampedReference(stamped, new int[1]) == node;
                    }), "stamped, store " + how + ", read " + asked + ", " + node);
                }
            }
        }
    }

    @Test
    @DisplayName("a mark not yet there does not order its reader after the thread about to set it")
    void aMarkNotThereYet() throws InterruptedException {
        for (Object node : new Object[] {new Object(), null}) {
            AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, false);
            assertTrue(reported(box -> HappensBefore.releasePair(marked, "value", node, 1), // as a set does first
                    () -> !TelemetryRegistry.isMarkedMarkableReference(marked)));
            assertTrue(reported(box -> HappensBefore.swappingPair(marked, "value", node, 1, null), // as a swap does
                    () -> !TelemetryRegistry.isMarkedMarkableReference(marked)));
        }
    }

    @Test
    @DisplayName("a mark whose thread stalled before it could say so orders its reader all the same")
    void aStalledMark() throws InterruptedException {
        for (Object node : new Object[] {new Object(), null}) {
            AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, false);
            assertFalse(reported(box -> {
                HappensBefore.swappingPair(marked, "value", node, 1, null);
                assertTrue(marked.attemptMark(node, true));
            }, () -> TelemetryRegistry.isMarkedMarkableReference(marked)), "" + node);
        }
    }

    @Test
    @DisplayName("a swap to the pair that is there stores nothing: its thread comes after the store, and nobody after it")
    void aSwapThatChangesNothing() throws InterruptedException {
        Object node = new Object();
        for (boolean attempt : new boolean[] {true, false}) {
            for (boolean isMarked : new boolean[] {true, false}) {
                AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, isMarked);
                BooleanSupplier same = () -> attempt ? TelemetryRegistry.attemptMarkMarkableReference(marked, node, true)
                        : TelemetryRegistry.compareAndSetMarkableReference(marked, node, node, true, true);
                if (isMarked) {
                    assertTrue(reported(box -> assertTrue(same.getAsBoolean()),
                            () -> TelemetryRegistry.isMarkedMarkableReference(marked)));
                } else {
                    assertFalse(reported(box -> TelemetryRegistry.setMarkableReference(marked, node, true), same));
                }
            }
            for (int stamp : new int[] {1, 0}) {
                AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(node, stamp);
                BooleanSupplier same = () -> attempt ? TelemetryRegistry.attemptStampStampedReference(stamped, node, 1)
                        : TelemetryRegistry.compareAndSetStampedReference(stamped, node, node, 1, 1);
                if (stamp == 1) {
                    assertTrue(reported(box -> assertTrue(same.getAsBoolean()),
                            () -> TelemetryRegistry.getStampStampedReference(stamped) == 1));
                } else {
                    assertFalse(reported(box -> TelemetryRegistry.setStampedReference(stamped, node, 1), same));
                }
            }
        }
        AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>(node, true);
        assertTrue(reported(box -> TelemetryRegistry.setMarkableReference(marked, node, true),
                () -> TelemetryRegistry.isMarkedMarkableReference(marked)), "nor does a set of it");
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>(node, 1);
        assertTrue(reported(box -> TelemetryRegistry.setStampedReference(stamped, node, 1),
                () -> TelemetryRegistry.getStampStampedReference(stamped) == 1));
    }

    /** A store by one thread, and a swap by the other that expects what it stored. */
    private record Claim(String how, Runnable store, BooleanSupplier swap) {
    }

    /** A weak swap may fail for no reason, so whoever uses one repeats it. */
    private static boolean retried(BooleanSupplier weakSwap) {
        while (!weakSwap.getAsBoolean()) {
            Thread.onSpinWait();
        }
        return true;
    }

    /** Each way to claim what another thread stored, with the store it expects. */
    private static List<Claim> claims() {
        AtomicBoolean flag = new AtomicBoolean();
        AtomicBoolean weakFlag = new AtomicBoolean();
        AtomicInteger count = new AtomicInteger();
        AtomicInteger weakCount = new AtomicInteger();
        AtomicLong tally = new AtomicLong();
        AtomicLong weakTally = new AtomicLong();
        AtomicReference<Object> slot = new AtomicReference<>();
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>("node", 0);
        AtomicStampedReference<Object> restamped = new AtomicStampedReference<>("node", 0);
        AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>("node", false);
        AtomicMarkableReference<Object> remarked = new AtomicMarkableReference<>("node", false);
        AtomicStampedReference<Object> ownStamps = new OwnStamps("node");
        AtomicMarkableReference<Object> ownMarks = new OwnMarks("node");
        return List.of(
                new Claim("AtomicBoolean", () -> TelemetryRegistry.setAtomicBoolean(flag, true),
                        () -> TelemetryRegistry.compareAndSetAtomicBoolean(flag, true, false)),
                new Claim("AtomicBoolean, acquiring", () -> TelemetryRegistry.setAtomicBoolean(weakFlag, true),
                        () -> retried(() -> TelemetryRegistry.weakCompareAndSetAcquireAtomicBoolean(weakFlag, true, false))),
                new Claim("AtomicInteger", () -> TelemetryRegistry.setAtomicInteger(count, 5),
                        () -> TelemetryRegistry.compareAndSetAtomicInteger(count, 5, 6)),
                new Claim("AtomicInteger, acquiring", () -> TelemetryRegistry.setAtomicInteger(weakCount, 5),
                        () -> retried(() -> TelemetryRegistry.weakCompareAndSetAcquireAtomicInteger(weakCount, 5, 6))),
                new Claim("AtomicLong", () -> TelemetryRegistry.setAtomicLong(tally, 5),
                        () -> TelemetryRegistry.compareAndSetAtomicLong(tally, 5, 6)),
                new Claim("AtomicLong, acquiring", () -> TelemetryRegistry.setAtomicLong(weakTally, 5),
                        () -> retried(() -> TelemetryRegistry.weakCompareAndSetAcquireAtomicLong(weakTally, 5, 6))),
                new Claim("AtomicReference", () -> TelemetryRegistry.setAtomicReference(slot, "ready"),
                        () -> TelemetryRegistry.compareAndSetAtomicReference(slot, "ready", "taken")),
                new Claim("AtomicStampedReference", () -> TelemetryRegistry.setStampedReference(stamped, "node", 1),
                        () -> TelemetryRegistry.compareAndSetStampedReference(stamped, "node", "taken", 1, 2)),
                new Claim("attemptStamp", () -> TelemetryRegistry.setStampedReference(restamped, "node", 1),
                        () -> TelemetryRegistry.attemptStampStampedReference(restamped, "node", 2)),
                new Claim("AtomicMarkableReference", () -> TelemetryRegistry.setMarkableReference(marked, "node", true),
                        () -> TelemetryRegistry.compareAndSetMarkableReference(marked, "node", "taken", true, false)),
                new Claim("attemptMark", () -> TelemetryRegistry.setMarkableReference(remarked, "node", true),
                        () -> TelemetryRegistry.attemptMarkMarkableReference(remarked, "node", false)),
                new Claim("stamps of a class of its own",
                        () -> TelemetryRegistry.setStampedReference(ownStamps, "node", 1),
                        () -> TelemetryRegistry.attemptStampStampedReference(ownStamps, "node", 2)),
                new Claim("marks of a class of its own",
                        () -> TelemetryRegistry.setMarkableReference(ownMarks, "node", true),
                        () -> TelemetryRegistry.attemptMarkMarkableReference(ownMarks, "node", false)));
    }

    @Test
    @DisplayName("a swap that won read what it expected, so its thread comes after the store of that")
    void aClaimOrdersItsWinner() throws InterruptedException {
        for (Claim claim : claims()) {
            assertFalse(reported(box -> claim.store().run(), claim.swap()), claim.how());
        }
    }

    @Test
    @DisplayName("a swap that lost read what was there instead, so its thread comes after the store of that")
    void aLostClaimOrdersAsARead() throws InterruptedException {
        AtomicBoolean flag = new AtomicBoolean(true);
        assertFalse(reported(box -> TelemetryRegistry.setAtomicBoolean(flag, false),
                () -> !TelemetryRegistry.compareAndSetAtomicBoolean(flag, true, false)));
        AtomicInteger count = new AtomicInteger();
        assertFalse(reported(box -> TelemetryRegistry.setAtomicInteger(count, 5),
                () -> !TelemetryRegistry.compareAndSetAtomicInteger(count, 4, 6)));
        AtomicReference<Object> slot = new AtomicReference<>();
        assertFalse(reported(box -> TelemetryRegistry.setAtomicReference(slot, "ready"),
                () -> !TelemetryRegistry.compareAndSetAtomicReference(slot, null, "taken")));
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>("node", 0);
        assertFalse(reported(box -> TelemetryRegistry.setStampedReference(stamped, "node", 1),
                () -> !TelemetryRegistry.compareAndSetStampedReference(stamped, "node", "taken", 0, 2)));
    }

    @Test
    @DisplayName("a swap that only releases orders whoever reads it, not its own thread")
    void aReleasingClaimOrdersNothing() throws InterruptedException {
        AtomicInteger count = new AtomicInteger();
        assertTrue(reported(box -> TelemetryRegistry.setAtomicInteger(count, 5), () -> retried(() -> TelemetryRegistry.weakCompareAndSetReleaseAtomicInteger(count, 5, 6))));
    }

    @Test
    @DisplayName("the next holder of a spinlock is not ordered after the last one by the hand-off itself")
    void aSpinlockHandOffOrdersNothing() throws InterruptedException {
        AtomicBoolean busy = new AtomicBoolean();
        assertTrue(reported(box -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicBoolean(busy, false, true));
            TelemetryRegistry.setAtomicBoolean(busy, false);
        }, () -> TelemetryRegistry.compareAndSetAtomicBoolean(busy, false, true)));
        AtomicInteger owned = new AtomicInteger();
        assertTrue(reported(box -> {
            assertTrue(TelemetryRegistry.compareAndSetAtomicInteger(owned, 0, 1));
            TelemetryRegistry.setAtomicInteger(owned, 0);
        }, () -> TelemetryRegistry.compareAndSetAtomicInteger(owned, 0, 1)));
        assertTrue(reported(box -> TelemetryRegistry.setAtomicBoolean(busy, true),
                () -> !TelemetryRegistry.compareAndSetAtomicBoolean(busy, false, true)), "nor whoever finds it taken");
    }

    @Test
    @DisplayName("whoever takes a flag that was closed from the start comes after the thread that opened it, which never took it")
    void anOpenedFlagOrdersItsTaker() throws InterruptedException {
        AtomicBoolean gate = new AtomicBoolean(true);
        assertFalse(reported(box -> TelemetryRegistry.setAtomicBoolean(gate, false),
                () -> TelemetryRegistry.compareAndSetAtomicBoolean(gate, false, true)));
        AtomicInteger turn = new AtomicInteger(1);
        assertFalse(reported(box -> TelemetryRegistry.setAtomicInteger(turn, 0),
                () -> TelemetryRegistry.compareAndSetAtomicInteger(turn, 0, 1)));
    }

    /** One side of an exchange: whether it is this side's turn, and how it hands the turn over. */
    private record Side(BooleanSupplier myTurn, BooleanSupplier handOver) {
    }

    /** Two threads that take turns, each saying it is done with a compare-and-set to a value used before. */
    private static Map<String, List<Side>> exchanges() {
        AtomicReference<Object> polled = new AtomicReference<>("one");
        AtomicReference<Object> claimed = new AtomicReference<>("one");
        AtomicReference<Object> owner = new AtomicReference<>();
        AtomicInteger ownerId = new AtomicInteger();
        AtomicStampedReference<Object> stampedOwner = new AtomicStampedReference<>(null, 0);
        AtomicReferenceArray<Object> element = new AtomicReferenceArray<>(new Object[] {"one"});
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>("node", 1);
        AtomicMarkableReference<Object> marked = new AtomicMarkableReference<>("node", true);
        AtomicBoolean flag = new AtomicBoolean(true);
        AtomicInteger count = new AtomicInteger(1);
        AtomicInteger state = new AtomicInteger(5);
        AtomicInteger witnessed = new AtomicInteger(5);
        AtomicLong tally = new AtomicLong(1);
        return Map.ofEntries(
                Map.entry("AtomicReference, read", List.of(
                        new Side(() -> TelemetryRegistry.getAtomicReference(polled) == "one",
                                () -> TelemetryRegistry.compareAndSetAtomicReference(polled, "one", "two")),
                        new Side(() -> TelemetryRegistry.getAtomicReference(polled) == "two",
                                () -> TelemetryRegistry.compareAndSetAtomicReference(polled, "two", "one")))),
                Map.entry("AtomicReference, claimed", List.of(
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicReference(claimed, "one", "busy"),
                                () -> TelemetryRegistry.compareAndSetAtomicReference(claimed, "busy", "two")),
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicReference(claimed, "two", "busy"),
                                () -> TelemetryRegistry.compareAndSetAtomicReference(claimed, "busy", "one")))),
                Map.entry("AtomicReference, the owner of a lock", List.of(
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicReference(owner, null, "first"),
                                () -> TelemetryRegistry.compareAndSetAtomicReference(owner, "first", null)),
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicReference(owner, null, "second"),
                                () -> TelemetryRegistry.compareAndSetAtomicReference(owner, "second", null)))),
                Map.entry("AtomicInteger, the owner of a lock", List.of(
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicInteger(ownerId, 0, 2),
                                () -> TelemetryRegistry.compareAndSetAtomicInteger(ownerId, 2, 0)),
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicInteger(ownerId, 0, 3),
                                () -> TelemetryRegistry.compareAndSetAtomicInteger(ownerId, 3, 0)))),
                Map.entry("AtomicStampedReference, the owner of a lock", List.of(
                        new Side(() -> TelemetryRegistry.compareAndSetStampedReference(stampedOwner, null, "first", 0, 0),
                                () -> TelemetryRegistry.compareAndSetStampedReference(stampedOwner, "first", null, 0, 0)),
                        new Side(() -> TelemetryRegistry.compareAndSetStampedReference(stampedOwner, null, "second", 0, 0),
                                () -> TelemetryRegistry.compareAndSetStampedReference(stampedOwner, "second", null, 0, 0)))),
                Map.entry("AtomicReferenceArray", List.of(
                        new Side(() -> TelemetryRegistry.getReferenceArray(element, 0) == "one",
                                () -> TelemetryRegistry.compareAndSetReferenceArray(element, 0, "one", "two")),
                        new Side(() -> TelemetryRegistry.getReferenceArray(element, 0) == "two",
                                () -> TelemetryRegistry.compareAndSetReferenceArray(element, 0, "two", "one")))),
                Map.entry("AtomicStampedReference", List.of(
                        new Side(() -> TelemetryRegistry.getStampStampedReference(stamped) == 1,
                                () -> TelemetryRegistry.compareAndSetStampedReference(stamped, "node", "node", 1, 2)),
                        new Side(() -> TelemetryRegistry.getStampStampedReference(stamped) == 2,
                                () -> TelemetryRegistry.attemptStampStampedReference(stamped, "node", 1)))),
                Map.entry("AtomicMarkableReference", List.of(
                        new Side(() -> TelemetryRegistry.isMarkedMarkableReference(marked),
                                () -> TelemetryRegistry.compareAndSetMarkableReference(marked, "node", "node", true, false)),
                        new Side(() -> !TelemetryRegistry.isMarkedMarkableReference(marked),
                                () -> TelemetryRegistry.attemptMarkMarkableReference(marked, "node", true)))),
                Map.entry("AtomicBoolean", List.of(
                        new Side(() -> TelemetryRegistry.getAtomicBoolean(flag),
                                () -> TelemetryRegistry.compareAndSetAtomicBoolean(flag, true, false)),
                        new Side(() -> !TelemetryRegistry.getAtomicBoolean(flag),
                                () -> TelemetryRegistry.compareAndSetAtomicBoolean(flag, false, true)))),
                Map.entry("AtomicInteger, read", List.of(
                        new Side(() -> TelemetryRegistry.getAtomicInteger(count) == 1,
                                () -> TelemetryRegistry.compareAndSetAtomicInteger(count, 1, 2)),
                        new Side(() -> TelemetryRegistry.getAtomicInteger(count) == 2,
                                () -> retried(() -> TelemetryRegistry.weakCompareAndSetReleaseAtomicInteger(count, 2, 1))))),
                Map.entry("AtomicInteger, claimed", List.of(
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicInteger(state, 5, 7),
                                () -> TelemetryRegistry.compareAndSetAtomicInteger(state, 7, 6)),
                        new Side(() -> TelemetryRegistry.compareAndSetAtomicInteger(state, 6, 7),
                                () -> TelemetryRegistry.compareAndSetAtomicInteger(state, 7, 5)))),
                Map.entry("AtomicInteger, exchanged", List.of(
                        new Side(() -> TelemetryRegistry.compareAndExchangeAtomicInteger(witnessed, 5, 7) == 5,
                                () -> TelemetryRegistry.compareAndExchangeAtomicInteger(witnessed, 7, 6) == 7),
                        new Side(() -> TelemetryRegistry.compareAndExchangeAtomicInteger(witnessed, 6, 7) == 6,
                                () -> TelemetryRegistry.compareAndExchangeReleaseAtomicInteger(witnessed, 7, 5) == 7))),
                Map.entry("AtomicLong", List.of(
                        new Side(() -> TelemetryRegistry.getAtomicLong(tally) == 1,
                                () -> TelemetryRegistry.compareAndSetAtomicLong(tally, 1, 2)),
                        new Side(() -> TelemetryRegistry.getAtomicLong(tally) == 2,
                                () -> TelemetryRegistry.compareAndSetAtomicLong(tally, 2, 1)))));
    }

    @Test
    @DisplayName("threads that take turns by swapping the same few values are ordered at every turn")
    void turnsTakenBySwapsAreOrdered() throws InterruptedException {
        TelemetryRegistry.start(); // a swap offers what it stores, and nobody else drains that here
        try {
            for (Map.Entry<String, List<Side>> exchange : exchanges().entrySet()) {
                RaceConditionDetector detector = new RaceConditionDetector();
                Box box = new Box();
                AtomicReference<Throwable> failed = new AtomicReference<>();
                List<Thread> threads = exchange.getValue().stream().map(side -> new Thread(() -> {
                    for (int turn = 0; turn < 2_000; turn++) {
                        while (!side.myTurn().getAsBoolean()) {
                            Thread.onSpinWait();
                        }
                        detector.recordFieldRead(box, "value");
                        box.value++;
                        detector.recordFieldWrite(box, "value");
                        assertTrue(side.handOver().getAsBoolean(), "it held the turn");
                    }
                })).toList();
                for (Thread thread : threads) {
                    thread.setDaemon(true);
                    thread.setUncaughtExceptionHandler((which, failure) -> failed.compareAndSet(null, failure));
                    thread.start();
                }
                for (Thread thread : threads) {
                    thread.join(60_000);
                    assertFalse(thread.isAlive(), exchange.getKey() + " did not finish: " + failed.get());
                }
                assertNull(failed.get(), exchange.getKey());
                assertEquals(4_000, box.value, exchange.getKey());
                assertFalse(detector.analyzeRaceConditions().hasIssues(), exchange.getKey());
            }
        } finally {
            TelemetryRegistry.stop();
        }
    }

    @Test
    @DisplayName("a swap that stalled before it could say so orders its reader, also when the value had been there before")
    void aStalledSwapOfAFamiliarValue() throws InterruptedException {
        AtomicInteger count = new AtomicInteger(5);
        TelemetryRegistry.setAtomicInteger(count, 6);
        TelemetryRegistry.setAtomicInteger(count, 5);
        assertFalse(reported(box -> {
            HappensBefore.swappingValue(count, "value", 6, HappensBefore.releasedSoFar(count, "value"));
            assertTrue(count.compareAndSet(5, 6)); // and its thread gets no further
        }, () -> TelemetryRegistry.getAtomicInteger(count) == 6));

        AtomicReference<Object> slot = new AtomicReference<>("one");
        TelemetryRegistry.setAtomicReference(slot, "two");
        TelemetryRegistry.setAtomicReference(slot, "one");
        assertFalse(reported(box -> {
            HappensBefore.swapping(slot, "value", "two");
            assertTrue(slot.compareAndSet("one", "two"));
        }, () -> TelemetryRegistry.getAtomicReference(slot) == "two"));
    }

    /** A swap whose thread looked at the slot, was overtaken by another store of the same value, and then stalled. */
    private record Overtaken(String how, Runnable announce, Runnable store, BooleanSupplier found) {
    }

    @Test
    @DisplayName("a swap that lost to another store of the same value, and stalled, orders nobody")
    void aStalledLoser() throws InterruptedException {
        AtomicInteger count = new AtomicInteger(5);
        Object seen = HappensBefore.releasedSoFar(count, "value");
        AtomicReference<Object> slot = new AtomicReference<>("one");
        Object slotSeen = HappensBefore.releasedSoFar(slot, "value");
        AtomicStampedReference<Object> stamped = new AtomicStampedReference<>("node", 1);
        Object stampSeen = HappensBefore.releasedSoFar(stamped, "value");
        for (Overtaken swap : List.of(
                new Overtaken("a number", () -> HappensBefore.swappingValue(count, "value", 6, seen),
                        () -> TelemetryRegistry.setAtomicInteger(count, 6),
                        () -> TelemetryRegistry.getAtomicInteger(count) == 6),
                new Overtaken("a reference", () -> HappensBefore.swapping(slot, "value", "two", slotSeen),
                        () -> TelemetryRegistry.setAtomicReference(slot, "two"),
                        () -> TelemetryRegistry.getAtomicReference(slot) == "two"),
                new Overtaken("a stamp", () -> HappensBefore.swappingPair(stamped, "value", "node", 2, stampSeen),
                        () -> TelemetryRegistry.setStampedReference(stamped, "node", 2),
                        () -> TelemetryRegistry.getStampStampedReference(stamped) == 2))) {
            AtomicReference<Throwable> failed = new AtomicReference<>();
            run(failed, swap.store());
            assertNull(failed.get(), swap.how());
            assertTrue(reported(box -> swap.announce().run(), swap.found()), swap.how());
        }
    }

    @Test
    @DisplayName("a swap that another thread undoes at once does not come after what that thread did before")
    void aSwapUndoneAtOnce() throws InterruptedException {
        for (int round = 0; round < 200; round++) {
            AtomicReference<Object> slot = new AtomicReference<>("off");
            RaceConditionDetector detector = new RaceConditionDetector();
            Box box = new Box();
            Thread undoing = new Thread(() -> {
                detector.recordFieldWrite(box, "value");
                while (!TelemetryRegistry.compareAndSetAtomicReference(slot, "on", "off")) {
                    Thread.onSpinWait();
                }
            });
            undoing.start();
            TelemetryRegistry.compareAndSetAtomicReference(slot, "off", "on");
            detector.recordFieldWrite(box, "value");
            undoing.join();
            assertTrue(detector.analyzeRaceConditions().hasIssues(), "it wrote before it looked, round " + round);
        }
    }

    /** Answers every question its own way, and one of them through another. */
    private static final class OwnMarks extends AtomicMarkableReference<Object> {
        OwnMarks(Object node) {
            super(node, false);
        }

        @Override
        public boolean isMarked() {
            return !super.isMarked();
        }

        @Override
        public Object getReference() {
            return "mine";
        }

        @Override
        public Object get(boolean[] markHolder) {
            markHolder[0] = isMarked();
            return getReference();
        }
    }

    /** As {@link OwnMarks}. */
    private static final class OwnStamps extends AtomicStampedReference<Object> {
        OwnStamps(Object node) {
            super(node, 1);
        }

        @Override
        public int getStamp() {
            return -super.getStamp();
        }

        @Override
        public Object getReference() {
            return "mine";
        }

        @Override
        public Object get(int[] stampHolder) {
            stampHolder[0] = 100;
            return "all mine";
        }
    }

    @Test
    @DisplayName("an atomic of the program's own class answers itself, and still orders its reader")
    void anAtomicOfTheProgramsOwn() throws InterruptedException {
        Object node = new Object();
        for (boolean aba : new boolean[] {false, true}) {
            if (aba) {
                AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectABAProblem(true).build()));
            }
            try {
                OwnMarks marked = new OwnMarks(node);
                assertTrue(TelemetryRegistry.isMarkedMarkableReference(marked));
                assertEquals("mine", TelemetryRegistry.getReferenceMarkableReference(marked));
                OwnStamps stamped = new OwnStamps(node);
                assertEquals(-1, TelemetryRegistry.getStampStampedReference(stamped));
                assertEquals("mine", TelemetryRegistry.getReferenceStampedReference(stamped));
                assertEquals("all mine", TelemetryRegistry.getStampedReference(stamped, new int[1]));
            } finally {
                if (aba) {
                    AsyncTestContext.uninstall();
                }
            }
        }
        for (int read = 0; read < 3; read++) {
            int asked = read;
            OwnMarks marked = new OwnMarks(node);
            assertFalse(reported(box -> TelemetryRegistry.setMarkableReference(marked, node, true), () -> switch (asked) {
                case 0 -> !TelemetryRegistry.isMarkedMarkableReference(marked);
                case 1 -> TelemetryRegistry.getReferenceMarkableReference(marked) != null;
                default -> TelemetryRegistry.getMarkableReference(marked, new boolean[1]) != null;
            }), "read " + asked);
            OwnStamps stamped = new OwnStamps(node);
            assertFalse(reported(box -> TelemetryRegistry.setStampedReference(stamped, node, 2), () -> switch (asked) {
                case 0 -> TelemetryRegistry.getStampStampedReference(stamped) == -2;
                case 1 -> TelemetryRegistry.getReferenceStampedReference(stamped) != null;
                default -> TelemetryRegistry.getStampedReference(stamped, new int[1]) != null;
            }), "read " + asked);
        }
    }

    @Test
    @DisplayName("a countdown of a latch at zero already publishes nothing")
    void aCountdownTooMany() throws InterruptedException {
        CountDownLatch open = new CountDownLatch(0);
        assertTrue(reported(box -> AgentConcurrencyUtilHooks.countDown(open),
                () -> AgentConcurrencyUtilHooks.getCount(open) == 0));

        CountDownLatch own = new CountDownLatch(1) {
            @Override
            public long getCount() {
                return 0; // which is no reason to believe it
            }
        };
        assertFalse(reported(box -> AgentConcurrencyUtilHooks.countDown(own),
                () -> AgentConcurrencyUtilHooks.getCount(own) == 0));
    }

    @Test
    @DisplayName("an element an addAll put into a concurrent key set orders whoever finds it, and one it found there does not")
    void anAddAllIntoAKeySet() throws InterruptedException {
        Set<Object> keys = ConcurrentHashMap.newKeySet();
        assertFalse(reported(box -> AgentCollectionHooks.collectionAddAll(keys, List.of("a", "k")),
                () -> AgentCollectionHooks.collectionContains(keys, equalTo("k"))));

        Set<Object> there = ConcurrentHashMap.newKeySet();
        there.addAll(List.of("a", "k"));
        assertTrue(reported(box -> AgentCollectionHooks.collectionAddAll(there, List.of("a", "k")),
                () -> AgentCollectionHooks.collectionContains(there, "k")), "it added nothing");
    }

    @Test
    @DisplayName("a future converts to itself, and a stage of somebody else's class to what it says")
    void aConversionReturnsWhatTheStageDoes() {
        CompletableFuture<Object> future = new CompletableFuture<>();
        assertSame(future, AgentConcurrencyUtilHooks.toCompletableFuture(future));

        CompletableFuture<Object> named = new CompletableFuture<>();
        CompletableFuture<Object> somebodyElses = new CompletableFuture<>() {
            @Override
            public CompletableFuture<Object> toCompletableFuture() {
                return named;
            }
        };
        assertSame(named, AgentConcurrencyUtilHooks.toCompletableFuture(somebodyElses));
    }
}
