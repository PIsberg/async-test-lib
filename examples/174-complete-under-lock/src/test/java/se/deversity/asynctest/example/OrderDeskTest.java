package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.CompletableFutureCompleteUnderLockDetector;
import se.deversity.asynctest.diagnostics.IssueSeverity;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ObjIntConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for OrderDesk.
 *
 * ========================================================================
 * DETECTOR: CompletableFutureCompleteUnderLockDetector (DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK)
 * ========================================================================
 *
 * complete runs every synchronous dependent of the future before it returns.
 *
 * THE BUG:
 *   - OrderDesk.confirmInsideTheLock: the dependents run with the desk's lock held
 *
 * THE FIX:
 *   - OrderDesk.confirm: the future is completed after the lock was released
 */
class OrderDeskTest {

    // -----------------------------------------------------------------------
    // Part 1: one caller at a time, both methods work.
    // -----------------------------------------------------------------------

    @Test
    void bothWorkSequentially() {
        var desk = new OrderDesk();
        var first = desk.open(1);
        var second = desk.open(2);

        desk.confirmInsideTheLock(1);
        desk.confirm(2);

        assertEquals("confirmed", first.join());
        assertEquals("confirmed", second.join());
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug.
    // -----------------------------------------------------------------------

    @Test
    void confirmInsideTheLock_keepsOtherCallersWaiting() throws InterruptedException {
        assertFalse(opensWhileAListenerIsBusy(OrderDesk::confirmInsideTheLock), "the desk is locked for the listener");
        assertTrue(opensWhileAListenerIsBusy(OrderDesk::confirm), "and is not once the lock was released first");
    }

    /** {@return whether another thread can open an order while a listener of the first is busy} */
    private static boolean opensWhileAListenerIsBusy(ObjIntConsumer<OrderDesk> confirm) throws InterruptedException {
        var desk = new OrderDesk();
        var busy = new CountDownLatch(1);
        var mailSent = new CountDownLatch(1);
        desk.open(1).thenAccept(state -> {
            busy.countDown();
            await(mailSent);
        });
        var confirming = new Thread(() -> confirm.accept(desk, 1));
        confirming.start();
        busy.await();
        var opening = new Thread(() -> desk.open(2));
        opening.start();
        boolean opened = opening.join(Duration.ofMillis(500));
        mailSent.countDown();
        confirming.join();
        opening.join();
        return opened;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void confirmInsideTheLock_isReported() {
        var detector = new CompletableFutureCompleteUnderLockDetector();
        var desk = new OrderDesk();
        mailWhenConfirmed(detector, desk, 1);
        synchronized (desk) { // what confirmInsideTheLock does, with a record around it
            detector.enterComplete(desk);
            desk.confirmInsideTheLock(1);
            detector.exitComplete();
        }

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("blockingCall", v.attributes().get("issue"));
        assertEquals("mail", v.attributes().get("dependent"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    private static void mailWhenConfirmed(CompletableFutureCompleteUnderLockDetector detector, OrderDesk desk, int id) {
        desk.open(id).thenAccept(state -> {
            detector.enterDependent("mail");
            detector.recordBlocking("HttpClient.send");
            detector.exitDependent();
        });
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH fails the test on a finding, so
    // switching confirm() to confirmInsideTheLock turns it red.
    // -----------------------------------------------------------------------

    private static final AtomicInteger NEXT = new AtomicInteger();

    private final OrderDesk desk = new OrderDesk();

    /** The detector asks the lock itself whether it is held, so the records may stay where they are. */
    private void confirm(int id) {
        desk.confirm(id);
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK},
               failOn = FailOn.HIGH)
    void ordersUnderTheRunner() {
        var detector = AsyncTestContext.completableFutureCompleteUnderLockDetector();
        int id = NEXT.incrementAndGet();
        mailWhenConfirmed(detector, desk, id);
        detector.enterComplete(desk);
        confirm(id);
        detector.exitComplete();
    }
}
