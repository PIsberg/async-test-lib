package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.ControlledSchedule;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A controlled schedule notices that a worker let a lock go in a wait no woven call reported (#2220).
 *
 * <p>Each round has three roles: one waits, one signals, and one polls at scheduling points until the
 * signal. The poller can always run, so the everyone-is-waiting fallback never hands the round to the
 * signaller; only the waiter's hold leaving the table does. The entries are the calls the agent weaves,
 * made by hand, and the waits are plain, as in a class outside {@code includes=}.
 */
class ControlledScheduleUnwovenWaitTest {

    private static final int ROUNDS = 10;

    private interface Role {
        void run() throws Exception;
    }

    /** Runs the three roles under {@link #ROUNDS} seeds; a stale hold ends one in a round timeout. */
    private static void rounds(Role waiter, Role signaller, Role reset) throws Exception {
        for (long seed = 1; seed <= ROUNDS; seed++) {
            reset.run();
            AtomicInteger roles = new AtomicInteger();
            AtomicInteger signalled = new AtomicInteger();
            AsyncTestConfig config = AsyncTestConfig.builder().threads(3).invocations(1).replaySeed(seed)
                    .controlledSchedule(true).preset(Preset.NONE).timeoutMs(8_000).licenseMockMode(true).build();
            assertDoesNotThrow(() -> AsyncTestRunner.run(config, () -> {
                switch (roles.getAndIncrement()) {
                    case 0 -> waiter.run();
                    case 1 -> {
                        signaller.run();
                        signalled.set(1);
                    }
                    default -> {
                        while (signalled.get() == 0) {
                            AsyncTestContext.schedulePoint();
                        }
                    }
                }
            }), "seed " + seed);
        }
    }

    private static final class Gate {
        private Object monitor = new Object();
        private boolean open;

        private void reset() {
            monitor = new Object();
            open = false;
        }

        private void open() {
            TelemetryRegistry.monitorEntered(monitor);
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
                TelemetryRegistry.monitorExited(monitor);
            }
        }
    }

    @Test
    void anUnwovenWaitLetsTheMonitorGoAndTakesEveryHoldAgain() throws Exception {
        Gate gate = new Gate();
        AtomicInteger waits = new AtomicInteger();
        rounds(() -> {
            Object monitor = gate.monitor;
            TelemetryRegistry.monitorEntered(monitor);
            synchronized (monitor) {
                TelemetryRegistry.monitorEntered(monitor);
                synchronized (monitor) {
                    boolean waited = false;
                    while (!gate.open) {
                        waited = true;
                        monitor.wait();
                    }
                    if (waited) {
                        waits.incrementAndGet();
                        int holds = ControlledSchedule.releasingForWait(monitor);
                        ControlledSchedule.reacquiredAfterWait(monitor, holds);
                        assertEquals(2, holds, "the waiter holds the monitor again, as often as before");
                    }
                    TelemetryRegistry.monitorExited(monitor);
                }
                TelemetryRegistry.monitorExited(monitor);
            }
        }, gate::open, gate::reset);
        assertTrue(waits.get() > 0, "no seed made the waiter wait, so nothing was exercised");
    }

    @Test
    void anOuterMonitorTheWaiterStillHoldsStaysInTheTable() throws Exception {
        Gate gate = new Gate();
        Object outer = new Object();
        AtomicInteger waits = new AtomicInteger();
        rounds(() -> {
            TelemetryRegistry.monitorEntered(outer);
            synchronized (outer) {
                Object monitor = gate.monitor;
                TelemetryRegistry.monitorEntered(monitor);
                synchronized (monitor) {
                    while (!gate.open) {
                        waits.incrementAndGet();
                        monitor.wait();
                    }
                    TelemetryRegistry.monitorExited(monitor);
                }
                int holds = ControlledSchedule.releasingForWait(outer);
                ControlledSchedule.reacquiredAfterWait(outer, holds);
                assertEquals(1, holds, "wait() lets go of the monitor waited on and of no other");
                TelemetryRegistry.monitorExited(outer);
            }
        }, gate::open, gate::reset);
        assertTrue(waits.get() > 0, "no seed made the waiter wait, so nothing was exercised");
    }

    @Test
    void aWorkerThatEscapedBeforeItWaitedIsNoticedToo() throws Exception {
        Gate gate = new Gate();
        rounds(() -> {
            Object monitor = gate.monitor;
            TelemetryRegistry.monitorEntered(monitor);
            synchronized (monitor) {
                Thread.sleep(50);               // escapes here, still holding the monitor
                while (!gate.open) {
                    monitor.wait();
                }
                TelemetryRegistry.monitorExited(monitor);
            }
        }, gate::open, gate::reset);
    }

    @Test
    void anUnwovenAwaitLetsAReentrantLockGo() throws Exception {
        awaitOn(new ReentrantLock(), false);
    }

    /** {@code lockOf} can ask only a {@code ReentrantLock} for its conditions, so even a woven await leaves this hold. */
    @Test
    void aWovenAwaitOnAWriteLocksConditionLetsTheLockGo() throws Exception {
        awaitOn(new ReentrantReadWriteLock().writeLock(), true);
    }

    private static void awaitOn(Lock lock, boolean wovenAwait) throws Exception {
        Condition opened = lock.newCondition();
        boolean[] open = new boolean[1];
        AtomicInteger waits = new AtomicInteger();
        rounds(() -> {
            AgentLockHooks.lock(lock);
            try {
                while (!open[0]) {
                    waits.incrementAndGet();
                    if (wovenAwait) {
                        AgentMonitorHooks.conditionAwait(opened);
                    } else {
                        opened.await();
                    }
                }
            } finally {
                AgentLockHooks.unlock(lock);
            }
        }, () -> {
            AgentLockHooks.lock(lock);
            try {
                open[0] = true;
                opened.signalAll();
            } finally {
                AgentLockHooks.unlock(lock);
            }
        }, () -> open[0] = false);
        assertTrue(waits.get() > 0, "no seed made the waiter wait, so nothing was exercised");
    }
}
