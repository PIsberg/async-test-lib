package se.deversity.asynctest.diagnostics;

import kotlinx.coroutines.flow.internal.SendingCollector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Collectors and channels are plain objects here: the detector judges them by identity, and
 * exempts kotlinx's SharedFlow types by name, which the corpus lane checks on the real classes.
 */
class KotlinFlowAndChannelConcurrencyDetectorTest {

    private static Violation only(KotlinFlowAndChannelConcurrencyDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0);
    }

    @Test
    @DisplayName("two emitters inside emit on one collector at once is HIGH")
    void overlappingEmitFires() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object collector = new Object();
        Object a = new Object();
        Object b = new Object();

        d.recordEmitStart(collector, a);
        d.recordEmitStart(collector, b);
        d.recordEmitEnd(collector, b);
        d.recordEmitEnd(collector, a);

        Violation v = only(d);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("concurrentEmit", v.attributes().get("issue"));
        assertEquals(1, v.attributes().get("count"));
    }

    @Test
    @DisplayName("emits one after another, from any number of emitters, are silent")
    void sequentialEmitsAreSilent() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object collector = new Object();
        Object a = new Object();
        Object b = new Object();

        for (int i = 0; i < 3; i++) {
            d.recordEmitStart(collector, a);
            d.recordEmitEnd(collector, a);
            d.recordEmitStart(collector, b);
            d.recordEmitEnd(collector, b);
        }

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("overlapping emits on the collector merge hands its flows are silent: its emit is a channel's send")
    void mergesOwnCollectorIsExempt() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object collector = new SendingCollector();

        d.recordEmitStart(collector, new Object());
        d.recordEmitStart(collector, new Object());

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("overlapping emits on two different collectors are silent")
    void differentCollectorsAreSilent() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object c1 = new Object();
        Object c2 = new Object();
        Object a = new Object();
        Object b = new Object();

        d.recordEmitStart(c1, a);
        d.recordEmitStart(c2, b);
        d.recordEmitEnd(c2, b);
        d.recordEmitEnd(c1, a);

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a null emitter is the calling thread, so two threads inside emit at once fire")
    void nullEmitterIsTheThread() throws InterruptedException {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object collector = new Object();
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            d.recordEmitStart(collector, null);
            inside.countDown();
            try {
                done.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            d.recordEmitEnd(collector, null);
        });
        other.start();
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        d.recordEmitStart(collector, null);
        d.recordEmitEnd(collector, null);
        done.countDown();
        other.join();

        assertEquals("concurrentEmit", only(d).attributes().get("issue"));
    }

    @Test
    @DisplayName("a coroutine still inside send on an open channel when the run ends is HIGH")
    void stuckSenderFires() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object channel = new Object();

        d.recordChannelWaitStart(channel, "send");

        Violation v = only(d);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("stuckChannelWaiter", v.attributes().get("issue"));
        assertEquals(1, v.attributes().get("senders"));
        assertEquals(0, v.attributes().get("receivers"));
    }

    @Test
    @DisplayName("a send or receive that returned is silent")
    void returnedWaitIsSilent() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object channel = new Object();

        d.recordChannelWaitStart(channel, "send");
        d.recordChannelWaitStart(channel, "receive");
        d.recordChannelWaitEnd(channel, "receive");
        d.recordChannelWaitEnd(channel, "send");

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a closed or cancelled channel is silent, whoever is still recorded inside it")
    void closedChannelIsSilent() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object channel = new Object();

        d.recordChannelWaitStart(channel, "receive");
        d.recordChannelClosed(channel);

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a waiter that returns within the teardown grace is silent")
    void returningWithinTheGraceIsSilent() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object channel = new Object();
        d.recordChannelWaitStart(channel, "receive");
        Thread late = new Thread(() -> {
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            d.recordChannelWaitEnd(channel, "receive");
        });
        late.start();

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("an unknown operation name, nulls and an unmatched end are ignored")
    void toleratesBadInput() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object channel = new Object();
        d.recordChannelWaitStart(channel, "peek");
        d.recordChannelWaitStart(null, "send");
        d.recordChannelWaitEnd(channel, "send");
        d.recordChannelClosed(null);
        d.recordEmitStart(null, new Object());
        d.recordEmitEnd(null, null);
        d.recordEmitEnd(new Object(), new Object());

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("reset forgets every collector and channel")
    void resetClears() {
        var d = new KotlinFlowAndChannelConcurrencyDetector();
        Object collector = new Object();
        d.recordEmitStart(collector, "a");
        d.recordEmitStart(collector, "b");
        d.recordChannelWaitStart(new Object(), "send");

        d.reset();

        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }
}
