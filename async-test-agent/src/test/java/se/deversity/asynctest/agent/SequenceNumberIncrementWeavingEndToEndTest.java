package se.deversity.asynctest.agent;

import com.example.agentfixture.SequenceNumberPoolBean;
import com.example.agentfixture.UpdatedSequenceNumberBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * HttpCore's change counter must stay silent (#1611): every lease reads the counter, every release
 * bumps it unconditionally, so another thread's bump lands between most reads and the next bump.
 * Before the fix this drew hundreds of check-then-update sequences at HIGH. The check-then-act the
 * rule exists for, {@code if (n.get() < LIMIT) n.incrementAndGet()}, is pinned by
 * {@code AtomicStoreTaintAnalysisTest} and by the corpus row
 * {@code idiom_boundedAdmission_checkThenIncrement}, which forces the overlap.
 */
@Tag("e2e")
class SequenceNumberIncrementWeavingEndToEndTest {

    private static AsyncFindings findings;

    private SequenceNumberPoolBean pool;
    private UpdatedSequenceNumberBean updated;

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
        findings = AsyncFindings.collect();
    }

    @BeforeEach
    void freshPool() {
        pool = new SequenceNumberPoolBean();
        updated = new UpdatedSequenceNumberBean();
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true)
    void leaseThenRelease() {
        pool.release(pool.lease());
        // The same counters in fields bumped through updaters and a VarHandle (#1654).
        updated.lease();
        updated.release();
    }

    @AfterAll
    static void noCheckThenUpdateIsReported() {
        try {
            findings.assertNotReported("AtomicNonAtomicUpdate");
        } finally {
            findings.close();
        }
    }
}
