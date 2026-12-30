package se.deversity.asynctest.agent;

import com.example.agentfixture.SwitchedBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestListener;
import se.deversity.asynctest.AsyncTestListenerRegistry;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code uninstrumentedRounds} runs the classes' own bytes, and what comes after it runs the agent's again (#2334).
 *
 * <p>Woven code says so itself: it publishes an event for a field access. The agent is installed as {@code -javaagent:}
 * installs it; {@link UninstrumentedRoundsAfterAttachTest} has the runtime attach.
 */
@Tag("e2e")
class UninstrumentedRoundsWeavingTest {

    private static final int WATCHED = 3;

    static final String OPTIONS = "includes=com.example.agentfixture,fields=true,collections=true";

    @BeforeAll
    static void install() {
        AsyncTestAgent.premain(OPTIONS, instrumentation());
    }

    static Instrumentation instrumentation() {
        Instrumentation inst;
        try {
            inst = ByteBuddyAgent.install();
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            inst = null;
        }
        assumeTrue(inst != null, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        return inst;
    }

    @Test
    @DisplayName("woven code publishes in the watched rounds, not in the extra ones, and again in the next run")
    void theCodeIsOutForTheExtraRoundsOnly() throws Throwable {
        SwitchedBean bean = new SwitchedBean();

        List<Long> first = eventsPerRound(2, bean::bump);
        List<Long> second = eventsPerRound(2, bean::bump);

        for (List<Long> run : List.of(first, second)) {
            assertEquals(WATCHED + 2, run.size());
            assertTrue(run.subList(0, WATCHED).stream().allMatch(events -> events > 0), "watched rounds publish: " + run);
            assertEquals(List.of(0L, 0L), run.subList(WATCHED, WATCHED + 2), "the others publish nothing: " + run);
        }
    }

    @Test
    @DisplayName("a class that first loads in an extra round is woven for the runs after it")
    void aClassLoadedWhileTheCodeIsOutIsWovenAfterwards() throws Throwable {
        List<Long> loading = eventsPerRound(1, () -> { }, () -> new SwitchedBean.LoadedLate().bump());
        assertEquals(0L, loading.get(WATCHED), "loaded with its own bytes: " + loading);

        List<Long> after = eventsPerRound(0, () -> new SwitchedBean.LoadedLate().bump());
        assertTrue(after.stream().allMatch(events -> events > 0), after.toString());
    }

    private static List<Long> eventsPerRound(int uninstrumented, AsyncTestRunner.Body body) throws Throwable {
        return eventsPerRound(uninstrumented, body, body);
    }

    /** Runs {@code watched} in the watched rounds and {@code extra} in the others. */
    private static List<Long> eventsPerRound(int uninstrumented, AsyncTestRunner.Body watched,
                                             AsyncTestRunner.Body extra) throws Throwable {
        List<Long> events = Collections.synchronizedList(new ArrayList<>());
        long[] before = new long[1];
        boolean[] watching = {true};
        AsyncTestListener counting = new AsyncTestListener() {
            @Override
            public void onInvocationStarted(int round, int threads) {
                watching[0] = round < WATCHED;
                before[0] = TelemetryRegistry.trackedAccesses();
            }

            @Override
            public void onInvocationCompleted(int round, long durationMs) {
                events.add(TelemetryRegistry.trackedAccesses() - before[0]);
            }
        };
        AsyncTestListenerRegistry.register(counting);
        try {
            AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(WATCHED)
                    .uninstrumentedRounds(uninstrumented).licenseMockMode(true).build(), () -> {
                        if (watching[0]) {
                            watched.run();
                        } else {
                            extra.run();
                        }
                    });
        } finally {
            AsyncTestListenerRegistry.unregister(counting);
        }
        return events;
    }
}
