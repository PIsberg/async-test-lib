package se.deversity.asynctest.agent;

import com.example.agentfixture.DelegatedStateBean;
import com.example.agentfixture.EnumKeyedStateBean;
import com.example.agentfixture.GuardedDelegatedStateBean;
import com.example.agentfixture.LockGuardedStateBean;
import com.example.agentfixture.SetFromMapBean;
import com.example.agentfixture.StaticTableBean;
import com.example.agentfixture.SuperCallingMapBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.report.Violation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins the capability {@code collections=true} adds, in both directions.
 *
 * <p>The corpus eval measured three documented-not-thread-safe classes producing no finding at all,
 * and they had one thing in common: their state lives in a JDK collection behind a final field, so
 * there is no field instruction to weave and the racing write happens where the agent never looks.
 * This test is that shape reduced to a fixture, and its guarded twin is the reason the mode is
 * safe to offer: a lock the test never declared still silences it, because the agent weaves the
 * monitor instruction alongside.
 *
 * <p>Driven through {@code @AsyncTest} rather than raw threads, unlike its field-weaving sibling,
 * because the hook resolves the detector from the live invocation context. That also means the
 * assertion runs on the path a user reads: a {@link Violation} on the report, not a detector
 * queried directly.
 */
@Tag("e2e")
class CollectionWeavingEndToEndTest {

    private static AsyncFindings findings;

    private final DelegatedStateBean unguarded = new DelegatedStateBean();
    private final GuardedDelegatedStateBean guarded = new GuardedDelegatedStateBean();
    private final LockGuardedStateBean lockGuarded = new LockGuardedStateBean();
    private final EnumKeyedStateBean enumKeyed = new EnumKeyedStateBean();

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
        AsyncTestListenerRegistry.register(BY_TEST);
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void unguardedDelegatedState() {
        unguarded.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void guardedDelegatedState() {
        guarded.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void lockGuardedDelegatedState() {
        lockGuarded.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void unguardedEnumKeyedState() {
        enumKeyed.record(java.util.concurrent.TimeUnit.SECONDS);
    }

    /** The first thread to get here runs the initializer, in the round the others read in. */
    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void tableFilledByAStaticInitializer() {
        assertEquals("name-3", StaticTableBean.name(3));
    }

    private static volatile String running = "";

    /** The tests that drew a finding on a {@code newSetFromMap} set. */
    private static final java.util.List<String> SET_FINDINGS =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private static final AsyncTestListener BY_TEST = new AsyncTestListener() {
        @Override
        public void onViolation(Violation violation) {
            if (violation.detector().contains("SharedCollection")
                    && String.valueOf(violation.attributes().get("report")).contains("SetFromMap")) {
                SET_FINDINGS.add(running);
            }
        }
    };

    @BeforeEach
    void noteTheTest(TestInfo info) {
        running = info.getTestMethod().orElseThrow().getName();
    }

    private final SetFromMapBean overConcurrent =
            new SetFromMapBean(new java.util.concurrent.ConcurrentHashMap<>());
    private final SetFromMapBean overSkipList =
            new SetFromMapBean(new java.util.concurrent.ConcurrentSkipListMap<>());
    private final SetFromMapBean overSynchronized =
            new SetFromMapBean(java.util.Collections.synchronizedMap(new java.util.HashMap<>()));
    private final SetFromMapBean overHashMap = new SetFromMapBean(new java.util.HashMap<>());

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void setOverAConcurrentMap() {
        overConcurrent.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void setOverASkipListMap() {
        overSkipList.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void setOverASynchronizedMap() {
        overSynchronized.record("key");
    }

    @AsyncTest(threads = 4, invocations = 25, detectAll = true)
    void setOverAHashMap() {
        overHashMap.record("key");
    }

    @Test
    @DisplayName("a super.get() call keeps its INVOKESPECIAL dispatch and does not recurse")
    void superCallsAreLeftAlone() {
        SuperCallingMapBean bean = new SuperCallingMapBean();
        bean.put("key", "value");

        assertEquals("value", bean.get("key"),
                "SuperCallingMapBean.get delegates with super.get. Substituting that call would "
                        + "turn it into a virtual call, dispatch back into this override and "
                        + "recurse until the stack ran out, which is what a StackOverflowError "
                        + "here means: check that CollectionAccessWeaver still restricts every "
                        + "substitution with onVirtualCall().");
    }

    @Test
    @DisplayName("weaving preserves program semantics: the map still ends up with what was put in it")
    void substitutionDoesNotChangeWhatTheProgramComputes() {
        DelegatedStateBean bean = new DelegatedStateBean();
        for (int i = 0; i < 100; i++) {
            bean.record("key-" + (i % 7));
        }
        assertEquals(7, bean.size(),
                "each collection call was replaced by a hook that records and then performs the "
                        + "original operation. A wrong count here means a substitution dropped or "
                        + "reordered the call rather than delegating it.");
    }

    private static boolean namesCollection(String type) {
        return findings.violations().stream()
                .filter(v -> v.detector().contains("SharedCollection"))
                .anyMatch(v -> String.valueOf(v.attributes().get("report")).contains(type));
    }

    @AfterAll
    static void aSetIsJudgedByTheMapBehindIt() {
        AsyncTestListenerRegistry.unregister(BY_TEST);
        assertTrue(SET_FINDINGS.contains("setOverAHashMap"),
                "a set over a HashMap is as unsafe as the map, so it must stay reported: " + SET_FINDINGS);
        assertEquals(java.util.Set.of("setOverAHashMap"), java.util.Set.copyOf(SET_FINDINGS),
                "a set over a concurrent or synchronized map is thread-safe (#1690)");
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            // The message is the headline; the collection this finding is about is named in the
            // rendered report the violation carries, which is also what the user reads.
            assertTrue(namesCollection("accessed at: write DelegatedStateBean.record(DelegatedStateBean.java:")
                            || namesCollection("accessed at: read DelegatedStateBean.record(DelegatedStateBean.java:"),
                    "#1721: the report must name the woven code that used the map, not a hook or the JDK. "
                            + "Findings were: " + findings.violations());
            boolean reportedOnUnguarded = namesCollection("HashMap");
            boolean reportedOnGuarded = namesCollection("TreeMap");
            boolean reportedOnLockGuarded = namesCollection("LinkedHashMap");

            assertTrue(reportedOnUnguarded,
                    "collections=true was supplied, so the HashMap inside DelegatedStateBean "
                            + "should have been recorded as read and written from four threads "
                            + "with no lock held. Nothing was reported, which means the "
                            + "substitution is not reaching SharedCollectionDetector: check that "
                            + "CollectionAccessWeaver's table still matches Map.get and Map.put, "
                            + "that AgentCollectionHooks resolves the invocation context, and that "
                            + "detectSharedCollections is on. Findings were: "
                            + findings.violations());

            assertFalse(reportedOnGuarded,
                    "GuardedDelegatedStateBean touches its TreeMap only inside a synchronized "
                            + "block on itself, and never declares that lock. The agent weaves the "
                            + "MONITORENTER, so the lockset must see a lock held across every "
                            + "access and report nothing. A finding here is a false positive on "
                            + "correct code, which is what makes collection weaving unsafe to "
                            + "ship: check that AsyncTestAgent still applies "
                            + "FieldAccessWeaver.visitor(false) when only collections=true is set. "
                            + "Findings were: " + findings.violations());
            assertFalse(reportedOnLockGuarded,
                    "LockGuardedStateBean touches its LinkedHashMap only while holding a "
                            + "ReentrantLock, and never declares that lock. A ReentrantLock emits "
                            + "no monitor instruction, so the only way it can be seen is the "
                            + "substituted lock() call: check that "
                            + "CollectionAccessWeaver.lockSubstitutions is still applied and that "
                            + "AgentLockHooks still records after acquiring. Findings were: "
                            + findings.violations());
            assertTrue(namesCollection("(EnumMap)"),
                    "EnumKeyedStateBean reads and writes an EnumMap from four threads with no "
                            + "lock. EnumMap.put takes an Enum key, so its call site carries a "
                            + "descriptor Map.put's row does not match: check that "
                            + "CollectionAccessWeaver still has a row for EnumMap.put. Without it "
                            + "the gets are recorded and no write is, and a map nobody wrote has "
                            + "nothing to report. Findings were: " + findings.violations());
            // Every report's advice mentions ArrayList; "(ArrayList)" is the finding's own type.
            assertFalse(namesCollection("(ArrayList)"),
                    "StaticTableBean fills its list in a static initializer and only reads it "
                            + "afterwards. The JVM runs an initializer once, under the class's "
                            + "initialization lock, before any other thread can read the list, so "
                            + "the adds cannot race with the gets: check that "
                            + "CollectionAccessWeaver still leaves the collection calls of a "
                            + "<clinit> alone, as FieldAccessWeaver does its field accesses. "
                            + "Findings were: " + findings.violations());
        } finally {
            findings.close();
        }
    }
}
