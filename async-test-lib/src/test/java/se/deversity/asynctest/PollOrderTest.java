package se.deversity.asynctest;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Phaser;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        assertTrue(running == Thread.State.WAITING || running == Thread.State.RUNNABLE, () -> "was " + running);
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
