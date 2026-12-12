package se.deversity.asynctest.extension;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hand-off of a run's held teardown judgement from the thread that ran it to the one that runs
 * {@code afterEach} (#2089): exactly one side judges, whichever order the two arrive in.
 */
@DisplayName("AsyncTestInvocationInterceptor.Handoff")
class HandoffTest {

    private final List<String> lateJudged = new CopyOnWriteArrayList<>();

    private AsyncTestInvocationInterceptor.Handoff<String> handoff() {
        return new AsyncTestInvocationInterceptor.Handoff<>(String.class, lateJudged::add);
    }

    @Test
    @DisplayName("a run that ends before afterEach waits hands its judgement over and does not judge it")
    void aRunThatEndedFirstIsJudgedByAfterEach() {
        var handoff = handoff();
        handoff.complete("held");
        assertEquals("held", handoff.await(0), "afterEach takes what the run handed over");
        assertTrue(lateJudged.isEmpty(), "and the run did not judge it as well: " + lateJudged);
    }

    @Test
    @DisplayName("a run still going when afterEach gives up judges its own judgement, once")
    void aRunAfterEachGaveUpOnJudgesItself() {
        var handoff = handoff();
        assertNull(handoff.await(0), "nothing handed over yet: afterEach gives up");
        handoff.complete("held");
        assertEquals(List.of("held"), lateJudged, "the run's own thread judges the verdict it still holds");
    }

    @Test
    @DisplayName("a run that held nothing hands nothing over and judges nothing")
    void aRunThatHeldNothing() {
        var handoff = handoff();
        handoff.complete(null);
        assertNull(handoff.await(0));
        var late = handoff();
        assertNull(late.await(0));
        late.complete(null);
        assertTrue(lateJudged.isEmpty(), "nothing to judge on either side: " + lateJudged);
    }

    @Test
    @DisplayName("afterEach waits for a run that ends within the wait")
    void afterEachWaitsForARunThatIsEnding() throws InterruptedException {
        var handoff = handoff();
        Thread run = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            handoff.complete("held");
        }, "run");
        run.start();
        assertEquals("held", handoff.await(10_000), "the run ended 200 ms into a 10 s wait");
        run.join();
        assertTrue(lateJudged.isEmpty(), "judged once, by afterEach: " + lateJudged);
    }
}
