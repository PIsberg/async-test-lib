package se.deversity.asynctest.agent;

import com.example.agentfixture.CasPublicationBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicNonAtomicUpdateDetector;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A state published by compareAndSet before the field its readers check (#1961), through the
 * woven calls: Sentinel's breaker swapped to OPEN and then wrote nextRetryTimestamp, so a thread
 * that saw OPEN in between read the old time and half-opened a breaker that had to stay open for
 * 10 s. The reader here comes in after the swap and before the stamp; the twin stamps first.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class EarlyPublicationWeavingTest {

    private static final long STAMP = Long.MAX_VALUE;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    /** Runs {@code body} on a new thread inside {@code context}, as a runner worker would. */
    private static Thread inContext(AsyncTestContext context, String name, Runnable body,
                                    AtomicReference<Throwable> failure) {
        Thread thread = new Thread(() -> {
            AsyncTestContext.install(context);
            try {
                body.run();
            } catch (Throwable t) { // NOPMD - handed to the test thread
                failure.set(t);
            } finally {
                AsyncTestContext.uninstall();
            }
        }, name);
        thread.start();
        return thread;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other side never arrived");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Opens the breaker on one thread, the stamp first or last, and lets another thread ask whether
     * a retry is due right after the swap. {@code retried} gets the reader's answer.
     */
    /** How the opener opens. */
    private enum Opening { SWAP_THEN_STAMP, STAMP_THEN_SWAP, UPDATE_THEN_STAMP }

    private static AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport run(Opening opening,
                                                                                AtomicBoolean retried)
            throws InterruptedException {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        CasPublicationBean breaker = new CasPublicationBean();
        CountDownLatch swapped = new CountDownLatch(1);
        CountDownLatch asked = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Runnable between = () -> {
            swapped.countDown();
            await(asked);
        };
        Thread opener = inContext(context, "opener", () -> {
            switch (opening) {
                case SWAP_THEN_STAMP -> assertTrue(breaker.openThenStamp(STAMP, between));
                case STAMP_THEN_SWAP -> assertTrue(breaker.stampThenOpen(STAMP, between));
                case UPDATE_THEN_STAMP -> breaker.updateThenStamp(STAMP, between);
            }
        }, failure);
        Thread caller = inContext(context, "caller", () -> {
            await(swapped);
            retried.set(breaker.retryDue(System.currentTimeMillis()));
            asked.countDown();
        }, failure);
        opener.join();
        caller.join();
        assertNull(failure.get(), () -> "a side failed: " + failure.get());
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.atomicNonAtomicUpdateDetector().analyze();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a reader that saw the swap to OPEN before the retry time was stamped is reported")
    void aStatePublishedBeforeItsFieldIsReported() throws InterruptedException {
        AtomicBoolean retried = new AtomicBoolean();
        AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport report = run(Opening.SWAP_THEN_STAMP, retried);
        assertTrue(retried.get(), "the caller saw OPEN with the old retry time, the early half-open");
        String text = report.toString();
        assertTrue(text.contains("CasPublicationBean.state") && text.contains("CasPublicationBean.nextRetry")
                        && text.contains("'opener'") && text.contains("'caller'") && text.contains("OPEN"),
                "the caller read nextRetry after it saw OPEN and before the opener wrote it. Report: "
                        + report);
    }

    @Test
    @DisplayName("the same breaker stamping the retry time before the swap is silent")
    void aFieldWrittenBeforeTheSwapIsSilent() throws InterruptedException {
        AtomicBoolean retried = new AtomicBoolean();
        AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport report = run(Opening.STAMP_THEN_SWAP, retried);
        assertFalse(retried.get(), "the stamp was visible with OPEN, so no retry was due");
        assertFalse(report.toString().contains("compareAndSet store"), "Report: " + report);
    }

    @Test
    @DisplayName("an update function that opens and then a stamp is not judged as a publication")
    void anUpdateFormIsNotAPublication() throws InterruptedException {
        AtomicBoolean retried = new AtomicBoolean();
        AtomicNonAtomicUpdateDetector.AtomicNonAtomicUpdateReport report = run(Opening.UPDATE_THEN_STAMP, retried);
        assertTrue(retried.get(), "the caller still read the old time");
        assertFalse(report.toString().contains("compareAndSet store"),
                "updateAndGet stores what a function computed; only a compareAndSet is a published "
                        + "transition. Report: " + report);
    }
}
