package se.deversity.asynctest.agent;

import com.example.agentfixture.SynchronizedIterationBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The silent twins of {@code SynchronizedSetIterationWeavingTest} (#996, item 2): a synchronized
 * set iterated under its own monitor, and a synchronized map's key set, made in code the agent does
 * not weave, iterated under the map's monitor. The second is why sets of unknown origin used to be
 * skipped: judged against itself, the view would read as unguarded.
 */
@Tag("e2e")
class SynchronizedSetIterationSparesTheMutexTest {

    private static AsyncFindings findings;
    private static final SynchronizedIterationBean BEAN = new SynchronizedIterationBean();
    private static final Set<String> SET = Collections.synchronizedSet(new HashSet<>(Set.of("a", "b")));
    private static final Map<String, String> MAP =
            Collections.synchronizedMap(new HashMap<>(Map.of("a", "1", "b", "2")));
    /** Taken here, unwoven, so the run never sees the view come out of the map. */
    private static final Set<String> MAP_KEYS = MAP.keySet();
    private static final Properties PROPERTIES = new Properties();
    private static final SortedMap<String, String> SORTED =
            Collections.synchronizedSortedMap(new TreeMap<>(Map.of("a", "1", "b", "2")));
    private static final SortedMap<String, String> PART = SORTED.headMap("b");

    static {
        PROPERTIES.setProperty("a", "1");
    }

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
        findings = AsyncFindings.collect();
    }

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.SYNCHRONIZED_COLLECTION_ITERATION)
    void iteratesTheSetHoldingIt() {
        BEAN.iterateHolding(SET, SET);
    }

    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.SYNCHRONIZED_COLLECTION_ITERATION)
    void iteratesTheMapViewHoldingTheMap() {
        BEAN.iterateHolding(MAP, MAP_KEYS);
    }

    /** Weakly consistent views, which is what {@code Properties} documents since JDK 9 (#2379). */
    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.SYNCHRONIZED_COLLECTION_ITERATION)
    void walksPropertiesUnderNoLock() {
        BEAN.walkAndCopy(PROPERTIES);
    }

    /** The lock of a part of a synchronized map is the map's, as the javadoc of {@code synchronizedSortedMap} shows it (#2380). */
    @AsyncTest(threads = 2, invocations = 2, includes = DetectorType.SYNCHRONIZED_COLLECTION_ITERATION)
    void walksAPartOfAMapHoldingTheMap() {
        BEAN.walkAndCopyHolding(SORTED, PART);
    }

    @AfterAll
    static void nothingIsReported() {
        try {
            assertTrue(findings.violationsFrom("SynchronizedCollectionIteration").isEmpty(),
                    "each holds the monitor the wrapper locks on, or needs none: "
                            + findings.violations());
        } finally {
            findings.close();
        }
    }
}
