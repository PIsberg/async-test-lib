package se.deversity.asynctest.agent;

import com.example.agentfixture.JdkLockedCallbacks;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.function.Executable;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Code the JDK calls while it holds a lock of its own is guarded by that lock, though no woven
 * instruction took it (#2269). The same code with no lock in common is still reported.
 */
@Tag("e2e")
class JdkLockedCallbackWeavingTest {

    private static AsyncFindings findings;
    private static final JdkLockedCallbacks CODE = new JdkLockedCallbacks();
    private static final AtomicInteger CALLS = new AtomicInteger();

    @BeforeAll
    static void attach() {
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

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void anLruCacheCountsEvictions() {
        CODE.evict(CALLS.getAndIncrement());
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void computeInASynchronizedMap() {
        CODE.computeInSyncMap();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void computeInAHashtable() {
        CODE.computeInHashtable();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void forEachOfASynchronizedList() {
        CODE.walkSyncList();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void copyOfASynchronizedList() {
        CODE.copySyncList();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void forEachOfAVector() {
        CODE.walkVector();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void sortOfASynchronizedList() {
        CODE.sortSyncList();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void collectionsSortOfASynchronizedList() {
        CODE.sortSyncListStatically();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void rewritesOfTheJdksEmptyCollections() {
        CODE.rewriteEmptyOnes();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void sortOfASharedList() {
        CODE.sortSharedList();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void replaceAllInAVector() {
        CODE.replaceAllInVector();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void replaceAllInAHashtable() {
        CODE.replaceAllInHashtable();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void afterANestedCallIntoAnotherMap() {
        CODE.computeAfterANestedCall();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void computeInTwoMaps() {
        CODE.computeInTwoMaps(CALLS.getAndIncrement() % 2 == 0);
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void forEachOfAConcurrentMap() {
        CODE.walkConcurrentMap();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void anInputStreamBehindABuffer() throws IOException {
        CODE.readBuffered();
    }

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, useVirtualThreads = false)
    void anInputStreamReadDirectly() throws IOException {
        CODE.readRaced();
    }

    @AfterAll
    static void verdict() {
        try {
            String found = findings.violationsFrom("AtomicityValidator").toString();
            List<Executable> checks = new ArrayList<>();
            for (String raced : List.of(".inTwoMaps", ".inConcurrentWalk", ".racedPosition")) {
                checks.add(() -> assertTrue(found.contains(raced), raced + " has no lock in common: " + found));
            }
            for (String guarded : List.of(".evictions", ".inSyncMap", ".inHashtable", ".inSyncList", ".inVector", ".inSort", ".inStaticSort",
                    ".inReplaceAll", ".inMapReplaceAll", ".inNestedCall", ".bufferedPosition")) {
                checks.add(() -> assertFalse(found.contains(guarded), guarded + " changes only under the JDK's lock: "
                        + found));
            }
            String walks = findings.violationsFrom("SynchronizedCollectionIterationDetector").toString();
            checks.add(() -> assertTrue(walks.equals("[]"), "forEach and toArray hold the mutex for the whole walk: " + walks));
            String shared = findings.violationsFrom("SharedCollectionDetector").toString();
            checks.add(() -> assertTrue(shared.contains("java.util.ArrayList"), "sort writes the list: " + shared));
            checks.add(() -> assertFalse(shared.contains("java.util.Collections$"), "nothing to write in: " + shared));
            assertAll(checks);
        } finally {
            findings.close();
        }
    }
}
