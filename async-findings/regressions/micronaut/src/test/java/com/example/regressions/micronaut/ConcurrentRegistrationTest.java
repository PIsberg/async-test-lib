package com.example.regressions.micronaut;

// caught-by #2000: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import io.micronaut.context.ApplicationContext;
import io.micronaut.inject.qualifiers.Qualifiers;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ConcurrentModificationException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.micronaut.Runs.causeChain;
import static com.example.regressions.micronaut.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Micronaut Core 5.3.0 {@code DefaultBeanDefinitionService}: {@code registerSingleton} appends to
 * per-type index lists that are plain {@code ArrayList}s (from {@code COMPUTE_INDEXES_FN}) while
 * lookups such as {@code getBeansOfType} iterate them, so a runtime registration racing a lookup or
 * another registration throws {@code ConcurrentModificationException} or
 * {@code ArrayIndexOutOfBoundsException}, and a list left with a null slot makes later lookups throw
 * {@code NullPointerException} (async-findings report 137, defect 1, #2000). The report saw an
 * exception in 100 of 100 rounds of 16 plain threads; copy-on-write index lists gave 0 of 100.
 *
 * <p>Invariant: registering singletons at runtime ({@code ApplicationContext.registerSingleton}, the
 * path plugins and configuration reloads use) never throws from the container's own index, and every
 * registered singleton can be found afterwards. Eight workers per round share one context; each
 * registers a named {@code String} singleton and calls {@code getBeansOfType(String.class)}. An
 * exception of those three types thrown by Micronaut code fails the round. The twin runs the same
 * calls under one application lock and checks that every one of the singletons is found by name.
 */
class ConcurrentRegistrationTest {

    private static final int THREADS = 8;
    private static final Object LOCK = new Object();

    private static void registerAndLookUp(ApplicationContext ctx, int i) {
        try {
            ctx.registerSingleton(String.class, "s" + i, Qualifiers.byName("n" + i), false);
            if (ctx.getBeansOfType(String.class).isEmpty()) {
                throw new AssertionError("getBeansOfType(String) is empty right after registering n" + i);
            }
        } catch (ConcurrentModificationException | ArrayIndexOutOfBoundsException | NullPointerException e) {
            if (!fromMicronaut(e)) {
                throw e;
            }
            throw new AssertionError("the bean index was corrupted by a concurrent registration: " + e, e);
        }
    }

    private static boolean fromMicronaut(Throwable e) {
        for (StackTraceElement frame : e.getStackTrace()) {
            if (frame.getClassName().startsWith("io.micronaut.")) {
                return true;
            }
        }
        return false;
    }

    /** Runs the rounds on one context and returns how many singletons were registered. */
    private static int run(boolean locked, int rounds) throws Throwable {
        AtomicInteger seq = new AtomicInteger();
        try (ApplicationContext ctx = ApplicationContext.run()) {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                int i = seq.getAndIncrement();
                Usefulness.meet();
                if (locked) {
                    synchronized (LOCK) {
                        registerAndLookUp(ctx, i);
                    }
                } else {
                    registerAndLookUp(ctx, i);
                }
            });
            int found = 0;
            for (int i = 0; i < seq.get(); i++) {
                if (ctx.findBean(String.class, Qualifiers.byName("n" + i)).filter(("s" + i)::equals).isPresent()) {
                    found++;
                }
            }
            assertEquals(seq.get(), found, "registered singletons found by name");
            return found;
        }
    }

    @Test
    @Tag("async-finding-2000")
    void registeringSingletonsWhileOthersLookUpTheTypeCorruptsTheBeanIndex() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 200));
        assertTrue(causeChain(thrown).contains("the bean index was corrupted by a concurrent registration"),
                causeChain(thrown));
    }

    @Test
    void registrationsAndLookupsUnderOneLockAllSucceed() throws Throwable {
        assertEquals(THREADS * 30, run(true, 30));
    }
}
