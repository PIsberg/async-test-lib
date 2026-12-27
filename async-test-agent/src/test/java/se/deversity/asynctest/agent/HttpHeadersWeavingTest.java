package se.deversity.asynctest.agent;

import com.example.agentfixture.HttpHeadersBean;
import com.example.agentfixture.HttpHeadersBean.Use;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.EnumSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Threads that share the {@code Headers} of the JDK's HTTP server and use only what that class declares itself are
 * reported as those of any other {@code HashMap} are, and not under a lock (#2309).
 *
 * <p>Its own class because {@code selfAttach} is once per JVM and {@code forkEvery=1} gives each test class its own.
 */
@Tag("e2e")
@Timeout(120)
class HttpHeadersWeavingTest {

    @BeforeAll
    static void attachWithCollectionWeaving() {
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

    private static boolean reported(AsyncTestRunner.Body body) throws Throwable {
        try (AsyncFindings findings = AsyncFindings.collect()) {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(HttpHeadersBean.THREADS).invocations(5).detectSharedCollections(true)
                    .timeoutMs(60_000).licenseMockMode(true).build(), body);
            return findings.violations().stream().anyMatch(v -> v.detector().contains("SharedCollection"));
        }
    }

    @Test
    @DisplayName("set, add and getFirst of shared Headers are reported without a lock, and not with one")
    void theMethodsHeadersDeclareAreFollowed() throws Throwable {
        Set<Use> reported = EnumSet.noneOf(Use.class);
        Set<Use> reportedUnderALock = EnumSet.noneOf(Use.class);
        for (Use use : Use.values()) {
            HttpHeadersBean shared = new HttpHeadersBean();
            if (reported(() -> shared.use(use))) {
                reported.add(use);
            }
            HttpHeadersBean guarded = new HttpHeadersBean();
            if (reported(() -> guarded.useUnderALock(use))) {
                reportedUnderALock.add(use);
            }
        }
        assertEquals(EnumSet.allOf(Use.class), reported, "four threads, no lock");
        assertEquals(Set.of(), reportedUnderALock, "one thread at a time");
        assertFalse(reported(new HttpHeadersBean()::read), "nobody writes");
    }

    @Test
    void theProgramGetsTheSame() {
        assertEquals("text/plain2null", HttpHeadersBean.readBack());
    }
}
