package com.example.regressions.angusmail;

// caught-by #2027: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import jakarta.mail.Session;
import org.eclipse.angus.mail.imap.IdleManager;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.regressions.angusmail.Runs.causeChain;
import static com.example.regressions.angusmail.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Eclipse Angus Mail 2.0.5 {@code IdleManager}: a {@code stop()} that runs before the executor has
 * started the select task is lost (async-findings report 146, #2027). The constructor only submits
 * {@code select()}, whose first statement is {@code die = false}, so it overwrites the
 * {@code die = true} of that {@code stop()}; the select thread then blocks in
 * {@code Selector.select()} for good and {@code isRunning()} stays true. The report saw 5 of 5 on a
 * delayed or busy executor and 50 of 50 on a thread-per-task one. No mail server is involved: the
 * manager watches no folder.
 *
 * <p>Eight workers per round, five rounds, each creating a manager on an executor that starts the
 * task 50 ms late, as a busy shared pool would. After {@code stop()}, once the select task is
 * running, its thread must end within 1,000 ms and {@code isRunning()} must be false. The twin calls
 * {@code stop()} only after the select thread is blocked in {@code Selector.select()}, and asserts
 * that every one of the 40 select threads ended.
 */
class StopBeforeStartTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 5;
    private static final Session SESSION = Session.getInstance(new Properties());

    /** Waits until {@code thread} is blocked in a {@code Selector} or has ended. */
    private static boolean inSelect(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (thread.isAlive() && System.nanoTime() < deadline) {
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().endsWith("SelectorImpl")) {
                    return true;
                }
            }
            Thread.sleep(5);
        }
        return false;
    }

    private static void run(boolean stopAfterSelectStarted, AtomicInteger ended) throws Throwable {
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            AtomicReference<Thread> selectThread = new AtomicReference<>();
            Executor late = task -> {
                Thread t = new Thread(() -> {
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    task.run();
                }, "idle-select");
                t.setDaemon(true);
                selectThread.set(t);
                t.start();
            };
            IdleManager manager = new IdleManager(SESSION, late);
            Thread select = selectThread.get();
            try {
                Usefulness.meet(); // eight managers wait for their select task
                if (stopAfterSelectStarted) {
                    inSelect(select);
                }
                manager.stop();
                boolean blocked = inSelect(select); // the late task has started
                select.join(1_000);
                if (select.isAlive() || manager.isRunning()) {
                    throw new AssertionError("IdleManager.stop() was lost: 1,000 ms later the select thread is " + select.getState()
                            + (blocked ? " in Selector.select()" : "") + " and isRunning() is " + manager.isRunning());
                }
                ended.incrementAndGet();
            } finally {
                manager.stop(); // a second stop() ends a select thread the first one left running
            }
        });
    }

    @Test
    @Tag("async-finding-2027")
    void aStopBeforeTheSelectTaskStartsIsLost() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, new AtomicInteger()));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("IdleManager.stop() was lost: 1,000 ms later the select thread is RUNNABLE in Selector.select() and isRunning() is true"), chain);
    }

    @Test
    void aStopAfterTheSelectTaskStartedEndsIt() throws Throwable {
        AtomicInteger ended = new AtomicInteger();
        run(true, ended);
        assertEquals(THREADS * ROUNDS, ended.get(), "select threads that ended after stop()");
    }
}
