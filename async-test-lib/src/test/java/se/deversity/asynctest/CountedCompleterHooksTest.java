package se.deversity.asynctest;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountedCompleter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever counts a {@code CountedCompleter} down comes before the one that finds nothing pending, by whichever call, and all
 * of them before whoever finds the topmost task done (#2293).
 */
@Timeout(60)
class CountedCompleterHooksTest {

    private static final class Box {
        int value;
    }

    private final Box box = new Box();
    private RaceConditionDetector detector = new RaceConditionDetector();

    /** Has no {@code onCompletion} of its own. Its {@code compute()} is bracketed as the agent's weaver does it. */
    private static final class Part extends CountedCompleter<Void> {
        private final transient Consumer<Part> body;

        Part(CountedCompleter<?> parent, int pending, Consumer<Part> body) {
            super(parent, pending);
            this.body = body;
        }

        @Override
        public void compute() {
            AgentForkJoinHooks.computeStarting(this);
            body.accept(this);
            AgentForkJoinHooks.partEnded();
        }
    }

    private static Part part(CountedCompleter<?> parent, int pending) {
        return new Part(parent, pending, self -> { });
    }

    /** Updates the box, as {@code field} for a test that does so several times over. */
    private void update(String field) {
        detector.recordFieldRead(box, field);
        box.value++;
        detector.recordFieldWrite(box, field);
    }

    private boolean racy() {
        return detector.analyzeRaceConditions().hasIssues();
    }

    private static void onAThread(Runnable step) throws InterruptedException {
        List<Throwable> failed = new ArrayList<>();
        Thread thread = new Thread(step);
        thread.setUncaughtExceptionHandler((dead, thrown) -> failed.add(thrown));
        thread.start();
        thread.join();
        assertEquals(List.of(), failed);
    }

    @SuppressWarnings("unchecked")
    private static ForkJoinTask<Object> erased(ForkJoinTask<?> task) {
        return (ForkJoinTask<Object>) task;
    }

    /** Every call that takes a whole with one part pending to none, given the part. */
    private static Map<String, Consumer<Part>> waysToCountDown() {
        Map<String, Consumer<Part>> ways = new LinkedHashMap<>();
        ways.put("tryComplete", AgentForkJoinHooks::tryComplete);
        ways.put("propagateCompletion", AgentForkJoinHooks::propagateCompletion);
        ways.put("nextComplete", part -> assertNull(AgentForkJoinHooks.nextComplete(part)));
        ways.put("firstComplete", part -> assertNull(AgentForkJoinHooks.firstComplete(part.getCompleter())));
        ways.put("decrementPendingCountUnlessZero",
                part -> assertEquals(1, AgentForkJoinHooks.decrementPendingCountUnlessZero(part.getCompleter())));
        ways.put("addToPendingCount", part -> AgentForkJoinHooks.addToPendingCount(part.getCompleter(), -1));
        ways.put("compareAndSetPendingCount",
                part -> assertTrue(AgentForkJoinHooks.compareAndSetPendingCount(part.getCompleter(), 1, 0)));
        ways.put("complete", part -> AgentForkJoinHooks.complete(erased(part), null));
        return ways;
    }

    @Test
    @DisplayName("what a thread did before it counted a task down comes before whoever finds nothing pending, and what it did after does not")
    void whoeverCountsDownComesFirst() throws InterruptedException {
        for (Map.Entry<String, Consumer<Part>> way : waysToCountDown().entrySet()) {
            for (boolean updatesFirst : new boolean[] {true, false}) {
                detector = new RaceConditionDetector();
                Part whole = part(null, 1);
                Part part = part(whole, 0);
                onAThread(() -> {
                    if (updatesFirst) {
                        update("value");
                    }
                    way.getValue().accept(part);
                    if (!updatesFirst) {
                        update("value");
                    }
                });
                onAThread(() -> {
                    assertEquals(0, AgentForkJoinHooks.getPendingCount(whole));
                    update("value");
                });
                assertEquals(!updatesFirst, racy(), way.getKey() + ", updating first: " + updatesFirst);
            }
        }
    }

    @Test
    @DisplayName("a count that is not down yet orders nobody, and neither does one that is raised")
    void aPendingPartOrdersNobody() throws InterruptedException {
        Part whole = part(null, 2);
        onAThread(() -> {
            update("value");
            AgentForkJoinHooks.addToPendingCount(whole, 1);
            assertFalse(AgentForkJoinHooks.compareAndSetPendingCount(whole, 2, 1));
            assertTrue(AgentForkJoinHooks.compareAndSetPendingCount(whole, 3, 2));
        });
        onAThread(() -> {
            assertEquals(2, AgentForkJoinHooks.getPendingCount(whole));
            update("value");
        });
        assertTrue(racy());
    }

    @Test
    @DisplayName("parts of a task without an onCompletion come before whoever finds the topmost done, when the JDK goes up from the last too")
    void aTaskInBetweenPassesItsPartsOn() throws InterruptedException {
        Part whole = part(null, 0);
        Part middle = part(whole, 1);
        onAThread(() -> {
            update("first");
            AgentForkJoinHooks.tryComplete(part(middle, 0));
        });
        onAThread(() -> {
            update("second");
            AgentForkJoinHooks.complete(erased(part(middle, 0)), null);
        });
        onAThread(() -> {
            AgentForkJoinHooks.quietlyJoin(whole);
            assertTrue(whole.isCompletedNormally());
            update("first");
            update("second");
        });
        assertFalse(racy());
    }

    @Test
    @DisplayName("the topmost task is what nextComplete and tryComplete complete, and the calls answer as the JDK's own do")
    void theCallsAnswerAsTheJdksOwn() {
        Part whole = part(null, 1);
        Part one = part(whole, 0);
        Part other = part(whole, 0);
        assertSame(one, AgentForkJoinHooks.firstComplete(one));
        assertNull(AgentForkJoinHooks.nextComplete(one));
        assertSame(whole, AgentForkJoinHooks.nextComplete(other));
        assertFalse(whole.isDone());
        assertNull(AgentForkJoinHooks.nextComplete(whole));
        assertTrue(whole.isCompletedNormally());
        assertEquals(0, AgentForkJoinHooks.decrementPendingCountUnlessZero(whole));

        List<CountedCompleter<?>> last = new ArrayList<>();
        CountedCompleter<Void> root = new CountedCompleter<>() {
            @Override
            public void compute() {
                // nothing: its parts do the work
            }

            @Override
            public void onCompletion(CountedCompleter<?> caller) {
                last.add(caller);
            }
        };
        root.setPendingCount(1);
        Part first = part(root, 0);
        Part second = part(root, 0);
        AgentForkJoinHooks.tryComplete(first);
        assertFalse(root.isDone());
        AgentForkJoinHooks.tryComplete(second);
        assertTrue(root.isCompletedNormally());
        assertEquals(List.of(second), last);
    }

    private static Object workingFor() {
        AsyncTestContext context = AsyncTestContext.agentContext();
        return context == null ? "nobody" : context;
    }

    @Test
    @DisplayName("a part that is not handed over in the run is not the run's when helpComplete runs it")
    void whatHelpCompleteRunsIsNotTheRuns() throws InterruptedException {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder().detectAll(false).build());
        List<Object> unseen = new ArrayList<>();
        List<Object> seen = new ArrayList<>();
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            Part whole = new Part(null, 1, self -> {
                new Part(self, 0, part -> {
                    unseen.add(workingFor());
                    part.tryComplete();
                }).fork(); // by code the agent does not weave
                AgentForkJoinHooks.helpComplete(self, 1);
                seen.add(workingFor());
                self.tryComplete();
            });
            onAThread(() -> {
                AsyncTestContext.install(run);
                try {
                    AgentForkJoinHooks.poolExecute(one, whole);
                    whole.quietlyJoin();
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
        } finally {
            one.shutdownNow();
            assertTrue(one.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(List.of("nobody"), unseen);
        assertEquals(List.of(run), seen);
    }
}
