package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.GradedFindings;
import se.deversity.asynctest.diagnostics.InterruptMonitor;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.asynctest.diagnostics.InterruptSwallowingDetector;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A swallowing {@code InterruptedException} handler the agent found, reaching both interrupt
 * detectors through the hook alone.
 *
 * <p>The agent inserts the call at the start of a method whose handler neither rethrows nor
 * restores the flag. {@code INTERRUPT_MISHANDLING} is in the default preset and
 * {@code INTERRUPT_SWALLOWING} is not, so both hear it; each reports a location once however often
 * the method runs.
 */
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
class AgentInterruptHooksTest {

    /**
     * Every scenario here ends its run, which drops this thread's record, so the probe's gate is
     * closed again after each (#2139): a set, take, restore or drop that miscounted would show here.
     */
    @AfterEach
    void theGateIsClosedAfterEveryScenario() {
        assertEquals(0, AgentThreadHooks.pendingSelfSets(), "a record of a self-set flag is still counted");
    }

    private static AsyncTestContext installed() {
        AsyncTestContext context =
                new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        AsyncTestContext.install(context);
        return context;
    }

    @Test
    @DisplayName("a swallowing handler's method entered in a run is reported by both detectors, once")
    void bothDetectorsReportTheLocationOnce() throws InterruptedException {
        installed();
        try {
            String locations = "com.example.Poller.poll:42,com.example.Poller.drain:57";
            AgentThreadHooks.interruptSwallowingMethodEntered(locations);
            AgentThreadHooks.interruptSwallowingMethodEntered(locations);
            Thread other = new Thread(() -> { }, "other");
            other.start();
            other.join();

            InterruptSwallowingDetector.InterruptSwallowingReport swallowing =
                    AsyncTestContext.interruptSwallowingDetector().analyze();
            assertTrue(swallowing.hasIssues(), swallowing.toString());
            assertEquals(2, swallowing.structuredViolations.size(),
                    "two handlers, each once, however often the method ran: " + swallowing);
            assertTrue(swallowing.toString().contains("com.example.Poller.poll:42"),
                    swallowing.toString());

            InterruptMonitor.InterruptReport mishandling =
                    AsyncTestContext.interruptMonitor().analyze();
            assertEquals(2, mishandling.ignoredInterrupts.size(),
                    "INTERRUPT_MISHANDLING, the one the default preset runs, names each handler "
                            + "once too: " + mishandling);
            assertTrue(mishandling.toString().contains("com.example.Poller.drain:57"),
                    mishandling.toString());
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("outside a run the hook does nothing")
    void outsideARunNothingIsRecorded() {
        AgentThreadHooks.interruptSwallowingMethodEntered("com.example.Poller.poll:42");
        AsyncTestContext context = installed();
        try {
            assertFalse(AsyncTestContext.interruptSwallowingDetector().analyze().hasIssues(),
                    "woven code runs in plenty of places with no test in progress, and this "
                            + "run's detector was not even built then");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a retrying handler's method is a prompt; the handler running twice in one call is a fact (#2009)")
    void aRetryingHandlerIsAPromptUntilItRetries() {
        installed();
        try {
            String location = "com.example.Engine.collect:31";
            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location); // one interrupt, one run: a restore
            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location);

            InterruptMonitor.InterruptReport once = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(once.toString().contains(location), once.toString());
            assertEquals(List.of(TrustTier.PROMPT), tiers(once),
                    "each call ran the handler once, which a loop that restores and stops would too: "
                            + once);

            AgentThreadHooks.interruptRetryingMethodEntered(location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location);
            AgentThreadHooks.interruptRetryingFlagRestored(location, location); // the retried call threw at once

            InterruptMonitor.InterruptReport twice = AsyncTestContext.interruptMonitor().analyze();
            assertEquals(List.of(TrustTier.FACT), tiers(twice),
                    "the handler restored again in the same call: the retry threw at once and the loop "
                            + "went on without it. One finding, the prompt replaced: " + twice);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("another woven method entered between two restores does not start a new call of the first (#2009)")
    void anotherMethodBetweenTwoRestoresKeepsTheCall() {
        installed();
        try {
            String outer = "com.example.Engine.collect:31";
            String inner = "com.example.Shard.fetch:12";
            AgentThreadHooks.interruptRetryingMethodEntered(outer);
            AgentThreadHooks.interruptRetryingFlagRestored(outer, outer);
            AgentThreadHooks.interruptRetryingMethodEntered(inner); // the loop body calls another one
            AgentThreadHooks.interruptRetryingFlagRestored(outer, outer);

            InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(report.toString().contains(outer + " restored"), report.toString());
            assertEquals(List.of(TrustTier.FACT, TrustTier.PROMPT), tiers(report),
                    "the outer handler restored twice in one call of its method; the inner one only "
                            + "ran: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static final String LOOP = "com.example.Dispatcher.run:20";
    private static final String TASK = "com.example.Handler.on:7";

    // The hooks read the real flag, so each step does what the woven code around it does.

    /** A woven {@code Thread.currentThread().interrupt()}: the hook runs, then the call. */
    private static void set(String at) {
        AgentThreadHooks.interruptSetOnThisThread(at);
        Thread.currentThread().interrupt();
    }

    /** A blocking call throws for the flag, which clears it, and a woven catch takes it. */
    private static void caught(InterruptedException e, String loopExit) {
        Thread.interrupted();
        AgentThreadHooks.interruptCaught(e, loopExit);
    }

    /** A woven {@code Thread.interrupted()}. */
    private static boolean cleared() {
        boolean was = Thread.interrupted();
        AgentThreadHooks.interruptFlagCleared(was);
        return was;
    }

    private static List<String> loopExits() {
        InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
        return report.toString().lines().filter(line -> line.contains(LOOP)).toList();
    }

    /** Installs a run, runs {@code steps} and leaves the thread's flag clear. */
    private static void inARun(Runnable steps) {
        installed();
        try {
            steps.run();
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a loop that stops on the flag its own task set is reported, naming both places (#1964)")
    void aLoopStoppedByItsOwnTasksInterruptIsReported() {
        installed();
        try {
            set(TASK);                                   // the task sets the flag
            caught(new InterruptedException(), LOOP);    // take() throws at once

            InterruptMonitor.InterruptReport report = AsyncTestContext.interruptMonitor().analyze();
            assertTrue(report.hasIssues(), report.toString());
            String text = report.toString();
            assertTrue(text.contains(LOOP) && text.contains(TASK)
                            && text.contains(Thread.currentThread().getName()),
                    "the finding names the loop, the code that set the flag and the thread: " + text);
            assertEquals(List.of(TrustTier.PROMPT), tiers(report),
                    "a clear in unwoven code inside the blocking call is not seen (#2117), so it is a prompt: " + report);
            assertEquals(1, report.structuredViolations.size(), report.structuredViolations.toString());
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
    }

    @Test
    @DisplayName("a flag its own task set, cleared where nothing is woven, is not the one a later stop sets (#2117)")
    void aFlagClearedInUnwovenCodeIsNotTheStopsOrigin() {
        inARun(() -> {
            set(TASK);                                   // the task sets the flag
            Thread.interrupted();                        // code the agent does not weave clears it
            AgentThreadHooks.interruptCallProtected();   // the next take() of the loop, probed
            Thread.currentThread().interrupt();          // a stop from outside, unseen
            caught(new InterruptedException(), LOOP);    // takes it and leaves the loop
            assertEquals(List.of(), loopExits(), "the task's flag was gone before the stop arrived");
        });
    }

    @Test
    @DisplayName("an interrupt taken at a finally keeps its origin through a probe in it (#2117 review)")
    void aFinallyTakesTheInterruptBeforeItsProbe() {
        inARun(() -> {
            InterruptedException thrown = new InterruptedException();
            set(TASK);                                   // the task sets the flag
            Thread.interrupted();                        // take() throws, which clears it
            caught(thrown, null);                        // the finally around the take takes it
            AgentThreadHooks.interruptCallProtected();   // its unlock(), probed
            caught(thrown, LOOP);                        // the loop's catch, the same exception
            assertEquals(1, loopExits().size(), "the flag was taken at the finally, so the probe had "
                    + "nothing stale to drop: " + loopExits());
        });
    }

    @Test
    @DisplayName("the probe's gate closes again once every record of a self-set flag is taken or dropped (#2139)")
    void theProbesGateClosesAgain() {
        inARun(() -> {
            set(TASK);
            assertEquals(1, AgentThreadHooks.pendingSelfSets(), "this thread holds a record of its own flag");
            caught(new InterruptedException(), LOOP);   // taken by the loop's catch
            assertEquals(0, AgentThreadHooks.pendingSelfSets(), "a taken flag is no longer pending");
            set(TASK);
            Thread.interrupted();                       // cleared where nothing is woven
            AgentThreadHooks.interruptCallProtected();  // the probe drops the stale record
            assertEquals(0, AgentThreadHooks.pendingSelfSets(), "a dropped record is no longer pending");
            set(TASK);                                  // set again, and left set when the run ends
            assertEquals(1, AgentThreadHooks.pendingSelfSets(), "the run ends holding a record");
        });
        assertEquals(0, AgentThreadHooks.pendingSelfSets(), "the end of the run dropped the record it held");
    }

    @Test
    @DisplayName("with the gate closed, a probe on a thread with no thread-locals allocates nothing (#2139)")
    void aClosedGateProbeAllocatesNothing() throws InterruptedException {
        AllocationBudgets.assumeMeasurable();           // PIT's shared JVM measures no budget (#951)
        inARun(() -> {
            set(TASK);                                  // opens the gate, as any self-interrupt did
            caught(new InterruptedException(), LOOP);   // and closes it
        });
        assertEquals(0, AgentThreadHooks.pendingSelfSets(), "no thread in this JVM holds a record");
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long[] allocated = {-1};                        // a poller that died leaves this, and fails
        // A fresh thread has no thread-local map: a ThreadLocal.get() on it makes one, which a
        // virtual thread reaching a probe in a polling loop would pay for once per thread.
        Thread priming = new Thread(() -> Probes.callProtected(100_000), "priming-poller"); // loads Probes, compiles
        priming.start();
        priming.join();
        Thread poller = new Thread(() -> {
            long start = threads.getCurrentThreadAllocatedBytes(); // -1 when measuring is off
            Probes.callProtected(100_000);
            allocated[0] = threads.getCurrentThreadAllocatedBytes() - start;
        }, "poller");
        poller.start();
        poller.join();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "this JVM does not measure allocation, so the assertion below would pass by measuring nothing");
        // Under 136 bytes, not zero: a thread the JIT compiles for has constants resolved on it, once,
        // a few dozen bytes from the hook class's own string constants that moved with unrelated edits
        // (48 bytes at #2152; 80 in #2152's first attempt). The loop sits in Probes, which holds no
        // string constant, and a priming thread loads and compiles it first, so neither is charged
        // here. The thread-local map a probe reading INTERRUPT_ORIGIN makes is 136 bytes on its own,
        // so a gate that let probes through reads at least that.
        assertTrue(allocated[0] >= 0 && allocated[0] < 136, "100,000 probes with no record pending in the "
                + "JVM read one volatile each and touch no thread-local: " + allocated[0] + " bytes (-1: the "
                + "poller died)");
    }

    /** The measured probe loop, in a class with no string constant an OSR compile could resolve. */
    static final class Probes {
        private Probes() {
        }

        static void callProtected(int times) {
            for (int i = 0; i < times; i++) {
                AgentThreadHooks.interruptCallProtected();
            }
        }
    }

    /** An interface with a default {@code interrupt()}, which is no thread's override (#2150 review 3). */
    interface Stoppable {
        default void interrupt() {
            AgentThreadHooks.interruptSetOnThread(Thread.currentThread(), TASK); // a woven self.interrupt() in it
            Thread.currentThread().interrupt();
        }
    }

    /** A thread whose class overrides {@code interrupt()} and implements {@link Stoppable}. */
    static final class StoppableThread extends Thread implements Stoppable {
        StoppableThread(Runnable body) {
            super(body, "stoppable");
        }

        @Override
        public void interrupt() {
            super.interrupt();
        }
    }

    @Test
    @DisplayName("another object's default interrupt() on the stack is not the thread's own override (#2150 review 3)")
    void anInterfaceDefaultInterruptIsNotTheThreadsOverride() throws InterruptedException {
        int[] exits = {-1};
        Thread thread = new StoppableThread(() -> inARun(() -> {
            new Stoppable() { }.interrupt();             // a task's own set, inside an interface's default
            caught(new InterruptedException(), LOOP);    // and the loop leaves on it
            exits[0] = loopExits().size();
        }));
        thread.start();
        thread.join();
        assertEquals(1, exits[0], "the set made in another object's default interrupt() is the thread's own, "
                + "though the thread's class, which overrides interrupt(), implements that interface");
    }

    /** Named in {@link NeedsAbsentClass}'s signature, and hidden from the loader that defines it. */
    static final class AbsentClass {
        private AbsentClass() {
        }
    }

    /**
     * A thread whose class overrides {@code interrupt()} and declares a method naming a class its
     * loader cannot find, so {@code getDeclaredMethods()} on it throws (#2150 review 3). Public, with
     * a public constructor: it is defined again by another loader and made through reflection.
     */
    public static final class NeedsAbsentClass extends Thread {
        public NeedsAbsentClass(Runnable body) {
            super(body, "needs-absent-class");
        }

        @Override
        public void interrupt() {
            AgentThreadHooks.interruptSetOnThread(this, TASK); // the woven super.interrupt() of a helper
            super.interrupt();
        }

        public void use(AbsentClass absent) {
            // only its signature matters
        }
    }

    @Test
    @DisplayName("an override check that cannot read the thread's class still walks the stack (#2150 review 3)")
    void anUnreadableThreadClassStillHasItsOverrideFound() throws Exception {
        String needs = NeedsAbsentClass.class.getName();
        String absent = AbsentClass.class.getName();
        ClassLoader hiding = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    if (name.equals(absent)) {
                        throw new ClassNotFoundException(name);
                    }
                    if (name.equals(needs)) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) {
                            try (java.io.InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                                byte[] bytes = in.readAllBytes();
                                loaded = defineClass(name, bytes, 0, bytes.length);
                            } catch (java.io.IOException e) {
                                throw new ClassNotFoundException(name, e);
                            }
                        }
                        return loaded;
                    }
                    return super.loadClass(name, resolve);
                }
            }
        };
        Class<?> type = hiding.loadClass(needs);
        assertThrows(LinkageError.class, type::getDeclaredMethods, "the fixture's class cannot be read");
        int[] exits = {-1};
        Thread[] self = new Thread[1];
        Runnable body = () -> inARun(() -> {
            self[0].interrupt();                          // its override: a hook, then super.interrupt()
            caught(new InterruptedException(), LOOP);    // the loop leaves on it
            exits[0] = loopExits().size();
        });
        self[0] = (Thread) type.getConstructor(Runnable.class).newInstance(body);
        self[0].start();
        self[0].join();
        assertEquals(0, exits[0], "the hook inside the thread's own override is the override's caller's, even "
                + "when the class's methods cannot be listed");
    }

    @Test
    @DisplayName("a restore through a reference outside a run still pays back what a catch there took (#2152 review)")
    void aRestoreThroughAReferenceOutsideARunPaysBackTheTakenInterrupt() {
        try {
            caught(new InterruptedException(), null);            // outside a run, a catch takes one
            AgentThreadHooks.interruptSetOnThread(Thread.currentThread(), TASK); // and restores it, self.interrupt()
        } finally {
            Thread.interrupted();
        }
        inARun(() -> {
            set(TASK);                                   // the task sets the flag
            caught(new InterruptedException(), LOOP);    // and the loop leaves on it
            assertEquals(1, loopExits().size(), "the restore outside the run paid back what it owed, so the "
                    + "task's set in the run is its own: " + loopExits());
        });
    }

    @Test
    @DisplayName("a self-interrupt through a reference that would record nothing allocates nothing (#2152)")
    void anIgnoredSelfInterruptThroughAReferenceAllocatesNothing() throws InterruptedException {
        AllocationBudgets.assumeMeasurable();           // PIT's shared JVM measures no budget (#951)
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long[] allocated = {-1, -1};                     // a caller that died leaves these, and fails
        Thread caller = new Thread(() -> {
            Thread self = Thread.currentThread();
            for (int i = 0; i < 100_000; i++) {
                AgentThreadHooks.interruptSetOnThread(self, TASK); // warm: the thread-local map, the JIT
            }
            long start = threads.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < 100_000; i++) {
                AgentThreadHooks.interruptSetOnThread(self, TASK); // outside any run
            }
            allocated[0] = threads.getCurrentThreadAllocatedBytes() - start;
            installed();
            try {
                self.interrupt();                           // the flag is already set
                for (int i = 0; i < 100_000; i++) {
                    AgentThreadHooks.interruptSetOnThread(self, TASK);
                }
                start = threads.getCurrentThreadAllocatedBytes();
                for (int i = 0; i < 100_000; i++) {
                    AgentThreadHooks.interruptSetOnThread(self, TASK);
                }
                allocated[1] = threads.getCurrentThreadAllocatedBytes() - start;
            } finally {
                Thread.interrupted();
                AsyncTestContext.uninstall();
            }
        }, "self-interrupter");
        caller.start();
        caller.join();
        assertTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled(),
                "this JVM does not measure allocation, so the assertions below would pass by measuring nothing");
        // Under one byte a call, not zero: see aClosedGateProbeAllocatesNothing. One marked location is
        // 80 bytes and one walk about a kilobyte, so either, per call, is megabytes here.
        assertTrue(allocated[0] >= 0 && allocated[0] < 100_000, "100,000 self-interrupts outside a run, with "
                + "nothing owed, are ignored, so none builds the marked location or walks the stack: "
                + allocated[0] + " bytes");
        assertTrue(allocated[1] >= 0 && allocated[1] < 100_000, "100,000 self-interrupts with the flag already "
                + "set are ignored, so none builds the marked location or walks the stack: " + allocated[1] + " bytes");
    }

    @Test
    @DisplayName("a probe before the protected call keeps a flag its own task set while it is still set")
    void aProbeKeepsAFlagStillSet() {
        inARun(() -> {
            set(TASK);
            AgentThreadHooks.interruptCallProtected();   // the next take() of the loop, probed
            caught(new InterruptedException(), LOOP);
            assertEquals(1, loopExits().size(), "the flag the probe saw set was the task's");
        });
    }

    @Test
    @DisplayName("a loop stopped by its task's interrupt() through a stored Thread is reported too (#2098)")
    void aSelfInterruptThroughAStoredThreadIsTheThreadsOwn() {
        inARun(() -> {
            Thread self = Thread.currentThread();
            AgentThreadHooks.interruptSetOnThread(self, TASK); // a woven self.interrupt()
            self.interrupt();
            caught(new InterruptedException(), LOOP);
            List<String> exits = loopExits();
            assertEquals(1, exits.size(), "the task set the flag through a stored reference: " + exits);
            assertTrue(exits.get(0).contains(TASK), exits.toString());
            assertTrue(AsyncTestContext.interruptMonitor().analyze().toString().contains("the loop's shutdown"),
                    "a call through a reference is often a shutdown of the loop's own, and the finding says so");
        });
    }

    @Test
    @DisplayName("a self::interrupt run on its own thread interrupts it and marks the flag as its own; run for another thread, it only interrupts that one (#2118)")
    void aMethodReferenceInterruptsAndMarksOnlyItsOwnThread() {
        inARun(() -> {
            AgentThreadHooks.interruptThroughAMethodReference(Thread.currentThread(), TASK);
            assertTrue(Thread.currentThread().isInterrupted(), "the hook performs the interrupt");
            caught(new InterruptedException(), LOOP);
            List<String> exits = loopExits();
            assertEquals(1, exits.size(), "the thread set its flag through the reference: " + exits);
            assertTrue(exits.get(0).contains(TASK), exits.toString());
        });
        Thread other = new Thread(() -> { });
        inARun(() -> {
            AgentThreadHooks.interruptThroughAMethodReference(other, TASK);
            assertTrue(other.isInterrupted(), "the hook interrupts the thread the reference was bound to");
            Thread.currentThread().interrupt();                  // then a stop from outside
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the reference was bound to another thread");
        });
    }

    @Test
    @DisplayName("an interrupt() of another thread does not mark this thread's flag as its own (#2098)")
    void anInterruptOfAnotherThreadIsNotThisThreadsOwn() {
        Thread other = new Thread(() -> { });
        inARun(() -> {
            AgentThreadHooks.interruptSetOnThread(other, TASK); // a woven other.interrupt()
            other.interrupt();
            Thread.currentThread().interrupt();                  // then a stop from outside
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the woven interrupt() was of another thread");
        });
    }

    @Test
    @DisplayName("an outside interrupt restored through a stored Thread stays outside (#2098 review)")
    void anOutsideInterruptRestoredThroughAStoredThreadStaysOutside() {
        inARun(() -> {
            caught(new InterruptedException(), null);          // the task's sleep, interrupted by shutdown
            Thread self = Thread.currentThread();
            AgentThreadHooks.interruptSetOnThread(self, TASK); // a woven self.interrupt(), restoring it
            self.interrupt();
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(),
                    "the restore put back the interrupt from outside, through a reference or not");
        });
    }

    @Test
    @DisplayName("a loop stopped by an interrupt from outside is its shutdown, not a finding (#1964)")
    void aLoopStoppedFromOutsideIsSilent() {
        inARun(() -> {
            Thread.currentThread().interrupt();          // from outside: no woven set ran
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "nothing on this thread set the flag");
        });
    }

    @Test
    @DisplayName("a task that passes on a shutdown interrupt it caught does not make the stop its own (#1964)")
    void aRestoredOutsideInterruptStaysOutside() {
        inARun(() -> {
            caught(new InterruptedException(), null);    // the task's sleep, interrupted by shutdown
            set(TASK);                                   // the task restores it, correctly
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(),
                    "the restored flag came from the interrupt the task caught, which nothing here sent");
        });
    }

    @Test
    @DisplayName("a shutdown interrupt restored twice, by a helper and by its caller, is still from outside (#1964 review)")
    void aRestoreOfAFlagAlreadySetChangesNothing() {
        inARun(() -> {
            caught(new InterruptedException(), null);    // the helper's sleep, interrupted by shutdown
            set("com.example.Helper.sleep:12");          // the helper restores and throws a wrapper
            set(TASK);                                   // its caller catches the wrapper and restores again
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the second restore set a flag that was already set");
        });
    }

    @Test
    @DisplayName("a flag saved with Thread.interrupted() and restored keeps where it came from (#1964 review)")
    void aSavedAndRestoredFlagKeepsItsOrigin() {
        inARun(() -> {
            Thread.currentThread().interrupt();          // from outside, while the task runs
            assertTrue(cleared());                       // boolean was = Thread.interrupted()
            set(TASK);                                   // finally { if (was) interrupt(); }
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the restored flag is the one from outside");
        });
        inARun(() -> {
            set(TASK);                                   // now the task sets it itself
            assertTrue(cleared());
            set("com.example.Handler.on:9");
            caught(new InterruptedException(), LOOP);
            List<String> exits = loopExits();
            assertEquals(1, exits.size(), AsyncTestContext.interruptMonitor().analyze().toString());
            assertTrue(exits.get(0).contains(TASK), "the origin is where the flag was first set: " + exits);
        });
    }

    @Test
    @DisplayName("a flag this thread set, caught and restored again, still stops the loop as its own (#1964)")
    void aRestoredOwnInterruptStaysOwn() {
        inARun(() -> {
            set(TASK);
            caught(new InterruptedException(), null);    // the task's next sleep throws
            set("com.example.Handler.on:9");             // and it restores
            caught(new InterruptedException(), LOOP);
            List<String> exits = loopExits();
            assertEquals(1, exits.size(), AsyncTestContext.interruptMonitor().analyze().toString());
            assertTrue(exits.get(0).contains(TASK), "the origin is where the flag was first set: " + exits);
        });
    }

    @Test
    @DisplayName("one exception caught twice, by a resource's catch and the loop's, keeps its origin (#1964 review)")
    void theSameExceptionCaughtTwiceKeepsItsOrigin() {
        inARun(() -> {
            set(TASK);
            InterruptedException e = new InterruptedException();
            caught(e, null);                             // try-with-resources closes and rethrows it
            AgentThreadHooks.interruptCaught(e, LOOP);   // the loop's catch takes the same exception
            assertEquals(1, loopExits().size(), AsyncTestContext.interruptMonitor().analyze().toString());
        });
    }

    @Test
    @DisplayName("an interrupt a finished task took and dropped does not make the next task's flag a restore (#1964 review)")
    void aDroppedInterruptExpiresWithItsTask() {
        inARun(() -> {
            Thread.currentThread().interrupt();          // from outside
            swallowInATask();                            // a task takes it, drops it and returns
            set(TASK);                                   // the next task sets the flag itself
            caught(new InterruptedException(), LOOP);
            assertEquals(1, loopExits().size(), AsyncTestContext.interruptMonitor().analyze().toString());
        });
    }

    /** A task whose catch takes an interrupt and drops it. */
    private static void swallowInATask() {
        caught(new InterruptedException(), null);
    }

    @Test
    @DisplayName("a flag the task's own catch consumed, or Thread.interrupted() cleared, is gone before the loop stops (#1964)")
    void aConsumedOrClearedFlagIsGone() {
        inARun(() -> {
            set(TASK);
            caught(new InterruptedException(), null);    // swallowed by the task
            Thread.currentThread().interrupt();          // later, the shutdown
            caught(new InterruptedException(), LOOP);
            set(TASK);
            cleared();                                   // the loop clears after each task
            Thread.currentThread().interrupt();          // then the shutdown
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "neither stop came from a flag still set by this thread");
        });
    }

    @Test
    @DisplayName("a catch of Exception that took something else leaves the flag as it was (#1964)")
    void anotherExceptionDoesNotConsumeTheFlag() {
        inARun(() -> {
            set(TASK);
            AgentThreadHooks.interruptCaught(new IllegalStateException(), null);
            caught(new InterruptedException(), LOOP);
            assertEquals(1, loopExits().size(), AsyncTestContext.interruptMonitor().analyze().toString());
        });
    }

    @Test
    @DisplayName("a flag set before this run is not this run's, and one consumed outside a run is gone (#1964)")
    void aFlagFromOutsideTheRunIsNotTheRuns() {
        AsyncTestContext run = installed();
        try {
            set(TASK);
            AsyncTestContext.uninstall();
            caught(new InterruptedException(), null);    // consumed while no run is in place (#1964 review)
            AsyncTestContext.install(run);               // the same run again
            Thread.currentThread().interrupt();          // the stop, from outside
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the flag this thread set was consumed before the stop");
        } finally {
            Thread.interrupted();
            AsyncTestContext.uninstall();
        }
        set(TASK);                                       // outside any run, never consumed
        inARun(() -> {
            caught(new InterruptedException(), LOOP);
            assertEquals(List.of(), loopExits(), "the flag was set while no run was in place");
        });
    }

    private static List<TrustTier> tiers(InterruptMonitor.InterruptReport report) {
        return report.grades().stream().map(GradedFindings.Grade::tier).toList();
    }
}
