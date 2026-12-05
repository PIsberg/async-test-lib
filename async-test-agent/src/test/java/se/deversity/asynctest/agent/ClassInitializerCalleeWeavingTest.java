package se.deversity.asynctest.agent;

import com.example.agentfixture.ClinitConfiguredHolder;
import com.example.agentfixture.ClinitTableHolder;
import com.example.agentfixture.RunConfiguredType;
import com.example.agentfixture.RunTableHolder;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a static initializer sets up, through the methods it calls, is not a race (#1616).
 *
 * <p>The weavers leave {@code <clinit>} itself alone, because the JVM runs it once under the
 * class's initialization lock before any other thread can see the class (JLS 12.4.2). The methods
 * it calls were still woven, so Lucene's {@code StringField} constant, set up by setter calls in its
 * initializer, read as unlocked writes, and FreeMarker's table, filled by a helper, read as a
 * shared {@code HashMap} written by one thread. The twins make the same calls during the run, with
 * no lock, and must stay reported.
 *
 * <p>The holders are first touched inside the run, so their initializers run on a worker.
 */
@Tag("e2e")
class ClassInitializerCalleeWeavingTest {

    private static AsyncFindings findings;

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true)
    void readAConstantTheStaticInitializerSetUp() {
        ClinitConfiguredHolder.TYPE.omitNorms();
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true)
    void setUpAndReadTheTwinDuringTheRun() {
        try {
            RunConfiguredType.SHARED.setOmitNorms(true);
        } catch (IllegalStateException alreadyFrozen) {
            // another worker froze it first; the race is the point
        }
        RunConfiguredType.SHARED.freeze();
        RunConfiguredType.SHARED.omitNorms();
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true)
    void readATableTheStaticInitializerFilled() {
        ClinitTableHolder.lookup("one");
    }

    @AsyncTest(threads = 6, invocations = 20, detectAll = true)
    void fillAndReadTheTwinTableDuringTheRun() {
        RunTableHolder.put("one", 1);
        RunTableHolder.lookup("one");
    }

    @AfterAll
    static void onlyTheTwinsAreReported() {
        try {
            String all = String.valueOf(findings.violations());
            assertFalse(all.contains("ClinitConfiguredType"),
                    "the constant was set up in a static initializer, through setter calls, and "
                            + "only read after it; findings were: " + all);
            assertFalse(all.contains("ClinitTableHolder"),
                    "the table was filled in a static initializer, through a helper, and only "
                            + "read after it; findings were: " + all);
            assertTrue(all.contains("RunConfiguredType"),
                    "the twin's setters ran on every worker with no lock, which is a race; "
                            + "findings were: " + all);
            assertTrue(all.contains("RunTableHolder"),
                    "the twin's HashMap was written by every worker with no lock; findings were: "
                            + all);
        } finally {
            findings.close();
        }
    }
}
