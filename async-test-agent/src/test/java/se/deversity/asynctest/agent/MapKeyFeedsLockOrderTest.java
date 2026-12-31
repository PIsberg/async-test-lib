package se.deversity.asynctest.agent;

import com.example.agentfixture.RateBoard;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.LockOrderValidator;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that the lock a {@code ConcurrentHashMap} holds for a key while its function runs reaches
 * {@code LockOrderValidator} through the real weaver, with nothing recorded (#2344).
 *
 * <p>The two sides run one after the other, each on its own thread inside one test context, as in
 * {@link ConditionAwaitFeedsLockOrderTest}: overlapping, they could really deadlock.
 */
@Tag("e2e")
class MapKeyFeedsLockOrderTest {

    @BeforeAll
    static void attachWithCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true");
    }

    /** Runs each side on its own thread inside one context, in turn, and returns the report. */
    @SafeVarargs
    private static LockOrderValidator.LockOrderReport run(Consumer<RateBoard>... sides) throws InterruptedException {
        RateBoard board = new RateBoard();
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        for (Consumer<RateBoard> side : sides) {
            Thread thread = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    side.accept(board);
                } finally {
                    AsyncTestContext.uninstall();
                }
            });
            thread.start();
            thread.join();
        }
        AsyncTestContext.install(context);
        try {
            return AsyncTestContext.lockOrderValidator().validateLockOrder();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a lock taken in compute, and the key updated under that lock, are an inversion")
    void aLockInsideTheFunctionAndTheKeyUnderTheLock() throws InterruptedException {
        LockOrderValidator.LockOrderReport report =
                run(board -> board.updateAndTell("EUR"), board -> board.resetUnderTheLock("EUR"));

        assertEquals(1, report.inconsistentOrderings.size(), report::toString);
        assertTrue(report.toString().contains("ConcurrentHashMap key@1"), report::toString);
    }

    @Test
    @DisplayName("silent: the lock is taken after the map, and another key is no other half")
    void theFixAndAnotherKey() throws InterruptedException {
        LockOrderValidator.LockOrderReport fixed =
                run(board -> board.updateThenTell("EUR"), board -> board.resetUnderTheLock("EUR"));
        LockOrderValidator.LockOrderReport anotherKey =
                run(board -> board.updateAndTell("EUR"), board -> board.resetUnderTheLock("SEK"));

        assertFalse(fixed.hasIssues(), fixed::toString);
        assertFalse(anotherKey.hasIssues(), anotherKey::toString);
    }
}
