package se.deversity.asynctest.agent;

import com.example.agentfixture.PooledChunkBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.SharedCollectionDetector;
import se.deversity.asynctest.diagnostics.StringBuilderDetector;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a collection or a {@code StringBuilder} a pool's factory empties in its passivate step
 * is handed on with the pooled object (#2208), as a field written there is (#2141,
 * {@link OwnershipTransferWeavingTest}).
 *
 * <p>Attached with {@code collections=true} and without {@code fields=true}, on purpose: a woven
 * field read in the same callback releases the thread's whole clock, which would order the
 * collection calls before it and leave this class green with their own release missing. Its own class
 * since {@code selfAttach} is at-most-once per JVM; {@code reuseForks=false} gives it its own fork.
 */
@Tag("e2e")
class PassivateBufferHandOffTest {

    @BeforeAll
    static void attachWithCollectionWeavingOnly() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    @Test
    @DisplayName("a list and a StringBuilder the passivate step empties are still handed off (#2208)")
    void aPassivateClearOfABufferStaysInsideTheHandOff() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        Buffers found = inTurn(bean::fillThroughEmptyingPool);

        assertFalse(found.lines().hasIssues(),
                "the list is emptied inside returnObject before the idle deque hands the chunk on, so "
                        + "the next borrower's add is ordered after it. Findings: " + found.lines());
        assertFalse(found.text().hasIssues(), "the StringBuilder likewise. Findings: " + found.text());
    }

    @Test
    @DisplayName("a list and a StringBuilder emptied after the chunk is idle again are reported (#2208)")
    void aClearOfABufferAfterTheIdleOfferIsNotHandedOn() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        Buffers found = inTurn(bean::fillThroughIdleEmptyingPool);

        assertTrue(found.lines().hasIssues(),
                "nothing orders a clear made once the chunk is idle before the next borrower's add");
        assertTrue(found.text().hasIssues(), "the StringBuilder likewise");
    }

    private record Buffers(SharedCollectionDetector.SharedCollectionReport lines,
                           StringBuilderDetector.StringBuilderReport text) {
    }

    /**
     * Runs {@code work} on one thread and then on another under one context, and {@return what the
     * detectors of the chunk's buffers found}. The join is made from this unwoven class, so it
     * orders nothing the library sees.
     */
    private static Buffers inTurn(Runnable work) throws Exception {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AtomicReference<SharedCollectionDetector> lines = new AtomicReference<>();
        AtomicReference<StringBuilderDetector> text = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        for (int turn = 0; turn < 2; turn++) {
            Thread worker = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    lines.set(AsyncTestContext.sharedCollectionDetector());
                    text.set(AsyncTestContext.stringBuilderDetector());
                    work.run();
                } catch (Throwable t) { // NOPMD - rethrown below on the test thread
                    failed.compareAndSet(null, t);
                } finally {
                    AsyncTestContext.uninstall();
                }
            }, "buffer-worker-" + turn);
            worker.start();
            worker.join(10_000);
            assertFalse(worker.isAlive(), "worker " + turn + " did not finish");
        }
        if (failed.get() != null) {
            throw new AssertionError("a worker failed, so nothing was measured", failed.get());
        }
        return new Buffers(lines.get().analyze(), text.get().analyze());
    }
}
