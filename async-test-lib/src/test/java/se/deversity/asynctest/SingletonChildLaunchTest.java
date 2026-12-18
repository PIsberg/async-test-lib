package se.deversity.asynctest;

import kotlinx.coroutines.Job;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.CoroutineRunLendingTest.RunningJob;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a singleton's coroutine launches later, on a run's thread, is no leak of that run (#2214). A step
 * run through the hook anywhere in the JVM means {@code fields=true}, where the step names the launcher
 * and the parents are not asked, so what an earlier class of the same JVM stepped is forgotten first:
 * pitest runs every class in one.
 */
class SingletonChildLaunchTest {

    /** Each initialized by one test only. */
    private static final class TouchedInTheRun {
        static final Job CONSUMER = launched("TouchedInTheRun.start");
    }

    private static final class TouchedBeforeAnyRun {
        static final Job CONSUMER = launched("TouchedBeforeAnyRun.start");
    }

    private static final class TouchedByARunWithoutTheDetector {
        static final Job CONSUMER = launched("TouchedByARunWithoutTheDetector.start");
    }

    @BeforeEach
    void noStepWasWoven() {
        AgentCoroutineHooks.stepsWoven(false);
    }

    private static Job launched(String site) {
        return launched(null, site);
    }

    private static Job launched(@Nullable Job parent, String site) {
        Job job = new RunningJob(parent);
        AgentCoroutineHooks.coroutineLaunched(job, site);
        return job;
    }

    private interface Launches {
        List<Job> run();
    }

    /** {@return the leaks of a run whose body launches {@code launches}}, the jobs kept until it is analysed. */
    private static String leaksOf(Launches launches) {
        AsyncTestContext run = runWith(true);
        AsyncTestContext.install(run);
        List<Job> kept;
        try {
            kept = launches.run();
        } finally {
            AsyncTestContext.uninstall();
        }
        String report = run.unstructuredCoroutineLeakDetector.analyze().toString();
        assertTrue(kept.stream().allMatch(job -> ((RunningJob) job).isActive()), "kept reachable until here");
        return report;
    }

    private static AsyncTestContext runWith(boolean detector) {
        return new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectUnstructuredCoroutineLeak(detector).build());
    }

    @Test
    void aChildOfASingletonTouchedInTheRunIsNoLeak() {
        String report = leaksOf(() -> {
            Job child = launched(TouchedInTheRun.CONSUMER, "Singleton.child");
            Job grandchild = launched(new RunningJob(child), "Singleton.grandchild");
            Job own = launched("Body.launch");
            return List.of(child, grandchild, own, launched(own, "Body.child"));
        });

        assertTrue(report.contains("Body.launch") && report.contains("Body.child"),
                "the body's own coroutine and its child leaked: " + report);
        assertFalse(report.contains("Singleton.") || report.contains("TouchedInTheRun"),
                "a child lives no longer than the singleton's coroutine it belongs to: " + report);
    }

    @Test
    void aChildOfASingletonTouchedBeforeTheRunIsNoLeak() {
        Job consumer = TouchedBeforeAnyRun.CONSUMER; // as a @BeforeEach or a plain @Test would
        String report = leaksOf(() -> List.of(launched(consumer, "Singleton.child"), launched("Body.launch")));

        assertTrue(report.contains("Body.launch"), report);
        assertFalse(report.contains("Singleton.child"), "the class was initialized on a thread of no run: " + report);
    }

    @Test
    void aChildOfASingletonTouchedByARunWithoutTheDetectorIsNoLeak() {
        AsyncTestContext.install(runWith(false));
        Job consumer;
        try {
            consumer = TouchedByARunWithoutTheDetector.CONSUMER;
        } finally {
            AsyncTestContext.uninstall();
        }
        String report = leaksOf(() -> List.of(launched(consumer, "Singleton.child"), launched("Body.launch")));

        assertTrue(report.contains("Body.launch"), report);
        assertFalse(report.contains("Singleton.child"), "which detectors a run has must not decide it: " + report);
    }
}
