package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.DetectorTrust;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The accessors that woven code calls, on threads that know nothing of a test (#2335). Each must answer {@code null} when
 * there is no run, or one without its detector: an exception would come out of the program's own call.
 */
class AsyncTestContextWovenAccessorTest {

    private static List<Method> accessors() {
        return Arrays.stream(AsyncTestContext.class.getDeclaredMethods())
                .filter(m -> Modifier.isStatic(m.getModifiers()) && !Modifier.isPublic(m.getModifiers()))
                .filter(m -> m.getParameterCount() == 0 && !m.isSynthetic())
                .filter(m -> m.getReturnType().getPackageName().equals(DetectorTrust.class.getPackageName()))
                .toList();
    }

    private static List<String> answering(boolean something) throws ReflectiveOperationException {
        List<String> names = new ArrayList<>();
        for (Method accessor : accessors()) {
            if ((accessor.invoke(null) != null) == something) {
                names.add(accessor.getName());
            }
        }
        return names;
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    @Test
    void outsideARunEachAnswersNull() throws Exception {
        assertTrue(accessors().size() > 70, "they are found by reflection, " + accessors().size() + " of them");
        assertEquals(List.of(), answering(true));
    }

    @Test
    void andInARunWithoutItsDetector() throws Exception {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().preset(Preset.NONE).build()));

        assertEquals(List.of(), answering(true));
    }

    @Test
    void inARunWithAllItIsTheRunsOwn() throws Exception {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));

        assertEquals(Set.of("helperSemaphoreMisuseDetector", "helperLockLeakDetector"), Set.copyOf(answering(false)),
                "those two are for a thread that is no worker");
        List<String> others = new ArrayList<>();
        for (Method accessor : accessors()) {
            Object found = accessor.invoke(null);
            if (found != null && found != AsyncTestContext.detector(accessor.getReturnType())) {
                others.add(accessor.getName());
            }
        }
        assertEquals(List.of(), others);
    }

    /** A pool thread that runs a task of the run: it gets the run's detectors, less those that only judge workers. */
    @Test
    void onAThreadLentToTheRunItIsTheRunsOwnToo() throws Exception {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext before = AsyncTestContext.lend(run);
        try {
            List<String> answering = answering(true);
            assertTrue(answering.containsAll(Set.of("helperSemaphoreMisuseDetector", "helperLockLeakDetector")), answering::toString);
            assertTrue(answering.size() > accessors().size() / 2, answering::toString);
        } finally {
            AsyncTestContext.restoreLent(before);
        }
        assertEquals(List.of(), answering(true), "given back");
    }
}
