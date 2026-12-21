package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * {@code -Dasynctest.attributeUnownedThreads=true} counts a thread no run owns as the run's only while
 * no other {@code @AsyncTest} run overlaps it; an ordinary {@code @Test} running beside it is not
 * counted, so under JUnit parallel execution its threads would be taken as the run's (#2252). The
 * runner refuses the option there. A thread the body starts with a plain {@code new Thread} has no
 * owner without the agent, so whether it sees the run is whether the option is on.
 */
@E2E
class UnownedAttributionParallelRefusalTest {

    private static final String PROPERTY = "asynctest.attributeUnownedThreads";
    private static final AtomicReference<String> SEEN = new AtomicReference<>();

    @BeforeEach
    void optIn() {
        System.setProperty(PROPERTY, "true");
        SEEN.set("not run");
    }

    @AfterEach
    void optOut() {
        System.clearProperty(PROPERTY);
    }

    private static String run(boolean parallel) {
        EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(StrangerAsksForItsRun.class))
                .configurationParameter("junit.jupiter.execution.parallel.enabled", Boolean.toString(parallel))
                .execute()
                .testEvents()
                .assertStatistics(stats -> stats.failed(0));
        return SEEN.get();
    }

    @Test
    void aSerialSuiteTakesAThreadNoRunOwns() {
        assertEquals("the run's", run(false), "opted in and alone, the stranger works for the run");
    }

    @Test
    void underJUnitParallelExecutionTheOptionIsRefused() {
        assertEquals("no run", run(true),
                "an ordinary @Test beside the run would be taken as the run's: the option is refused");
    }

    /** The subject: one body that asks, from a thread no run owns, whose run it works for. */
    public static class StrangerAsksForItsRun {
        @AsyncTest(threads = 1, invocations = 1)
        void asks() throws InterruptedException {
            Thread stranger = new Thread(() -> SEEN.set(AsyncTestContext.agentContext() != null ? "the run's" : "no run"));
            stranger.start();
            stranger.join();
        }
    }
}
