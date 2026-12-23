package se.deversity.asynctest;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every woven {@code Deflater} and {@code Inflater} call tells {@code CONCURRENT_CLOSE_RACE}
 * (#2200): each operation hook brackets its call, and {@code end()} and {@code close()} are an
 * idempotent close. Each step runs on its own thread working for one run, joined before the next.
 */
class AgentZlibCloseRaceHooksTest {

    /** The run the steps of one case work for; a fresh one per case, as each case judges its own records. */
    private AsyncTestContext run = newRun();

    private static AsyncTestContext newRun() {
        return new AsyncTestContext(AsyncTestConfig.builder()
                .detectAll(false).detectConcurrentCloseRace(true).build());
    }

    /** One dynamic case per hook, each against a fresh run. */
    private Stream<DynamicTest> each(Stream<Method> hooks, Step.Of body) {
        return hooks.map(hook -> DynamicTest.dynamicTest(hook.toString(), () -> {
            run = newRun();
            body.run(hook);
        }));
    }

    interface Step {
        void run() throws Exception;

        /** A case's body, given the hook it is about. */
        interface Of {
            void run(Method hook) throws Exception;
        }
    }

    private void inRun(Step step) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread t = new Thread(() -> {
            AsyncTestContext.install(run);
            try {
                step.run();
            } catch (Throwable e) { // NOPMD AvoidCatchingThrowable - handed back to the test thread
                failed.set(e);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        t.start();
        t.join();
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
    }

    private List<Object> issues() {
        return run.concurrentCloseRaceDetector.analyze().structuredViolations.stream()
                .map(v -> v.attributes().get("issue"))
                .toList();
    }

    private static boolean closes(Method hook) {
        return hook.getName().equals("end") || hook.getName().equals("close");
    }

    /** Every public hook whose receiver is a Deflater or an Inflater. */
    static Stream<Method> zlibHooks() {
        return Arrays.stream(AgentSharedInstanceHooks.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers()))
                .filter(m -> m.getParameterCount() > 0
                        && (m.getParameterTypes()[0] == Deflater.class || m.getParameterTypes()[0] == Inflater.class));
    }

    static Stream<Method> operationHooks() {
        return zlibHooks().filter(m -> !closes(m));
    }

    static Stream<Method> closeHooks() {
        return zlibHooks().filter(AgentZlibCloseRaceHooksTest::closes);
    }

    private static Object receiverFor(Method hook) {
        return hook.getParameterTypes()[0] == Deflater.class ? new Deflater() : new Inflater();
    }

    /** Calls {@code hook} on {@code receiver}; an exception the call throws, as one on an ended stream does, is swallowed. */
    private static void call(Method hook, Object receiver) throws IllegalAccessException {
        Class<?>[] types = hook.getParameterTypes();
        Object[] args = new Object[types.length];
        args[0] = receiver;
        for (int i = 1; i < types.length; i++) {
            args[i] = types[i] == byte[].class ? new byte[8]
                    : types[i] == ByteBuffer.class ? ByteBuffer.allocate(8)
                    : (Object) 0;
        }
        try {
            hook.invoke(null, args);
        } catch (InvocationTargetException thrown) { // NOPMD EmptyCatchBlock - an ended stream refuses most calls
            // the hook handed on what the JDK threw; the span must still have ended
        }
    }

    private static Method endOf(Method hook) throws NoSuchMethodException {
        return AgentSharedInstanceHooks.class.getMethod("end", hook.getParameterTypes()[0]);
    }

    @Test
    void everyOperationAndBothClosesAreHooked() {
        assertEquals(17, operationHooks().count(), "setInput, deflate, inflate, finish and reset overloads");
        assertEquals(4, closeHooks().count(), "end() and close() on each type");
    }

    @TestFactory
    Stream<DynamicTest> anOperationAfterAnotherThreadsEndIsAUseAfterClose() {
        return each(operationHooks(), this::useAfterEnd);
    }

    private void useAfterEnd(Method hook) throws Exception {
        Object receiver = receiverFor(hook);
        Method end = endOf(hook);
        inRun(() -> end.invoke(null, receiver));
        inRun(() -> call(hook, receiver));
        inRun(() -> end.invoke(null, receiver));
        assertEquals(List.of("useAfterClose"), issues(),
                hook + " must bracket its call, and end its bracket when the call throws: one left open "
                        + "would make the last end a use during close as well");
    }

    @TestFactory
    Stream<DynamicTest> closesOnSeveralThreadsAreNotADoubleClose() {
        return each(closeHooks(), this::twoCloses);
    }

    private void twoCloses(Method hook) throws Exception {
        Object receiver = receiverFor(hook);
        inRun(() -> hook.invoke(null, receiver));
        inRun(() -> hook.invoke(null, receiver));
        assertFalse(run.concurrentCloseRaceDetector.analyze().hasIssues(),
                hook + " is idempotent, so a second one tears nothing down: " + issues());
    }

    @TestFactory
    Stream<DynamicTest> aCloseIsAClose() {
        return each(closeHooks(), this::useAfterClose);
    }

    private void useAfterClose(Method hook) throws Exception {
        Object receiver = receiverFor(hook);
        Method setInput = AgentSharedInstanceHooks.class.getMethod("setInput", receiver.getClass(), byte[].class);
        inRun(() -> hook.invoke(null, receiver));
        inRun(() -> setInput.invoke(null, receiver, new byte[8]));
        assertEquals(List.of("useAfterClose"), issues());
    }

    @Test
    void aSubclassIsNotTakenAtItsWord() throws Exception {
        Inflater pooled = new Inflater() {
        };
        inRun(() -> AgentSharedInstanceHooks.end(pooled));
        inRun(() -> AgentSharedInstanceHooks.setInput(pooled, new byte[8]));
        assertTrue(issues().isEmpty(),
                "a subclass may override end() to give the object back to a pool, so it is not followed");
    }
}
