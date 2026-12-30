package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks that feed {@code COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK} (#2327), each alone: every woven
 * call that completes a future, and every kind of synchronous dependent it may run.
 */
class AgentCompleteUnderLockHooksTest {

    /** The calls that run the dependents of a future on the calling thread. */
    private enum Call {
        COMPLETE("complete", f -> AgentConcurrencyUtilHooks.complete(f, "ok")),
        FAIL("completeExceptionally", f -> AgentConcurrencyUtilHooks.completeExceptionally(f, new IllegalStateException())),
        CANCEL("cancel", f -> AgentConcurrencyUtilHooks.cancel(f, false)),
        OBTRUDE("obtrudeValue", f -> AgentConcurrencyUtilHooks.obtrudeValue(f, "ok")),
        OBTRUDE_FAILURE("obtrudeException", f -> AgentConcurrencyUtilHooks.obtrudeException(f, new IllegalStateException()));

        private final String method;
        private final Consumer<CompletableFuture<Object>> on;

        Call(String method, Consumer<CompletableFuture<Object>> on) {
            this.method = method;
            this.on = on;
        }
    }

    private final ReentrantLock desk = new ReentrantLock();
    private final ReentrantLock audit = new ReentrantLock();
    private final CompletableFuture<Object> confirmation = new CompletableFuture<>();

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.COMPLETABLE_FUTURE_COMPLETE_UNDER_LOCK}).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static List<Violation> findings() {
        return AsyncTestContext.completableFutureCompleteUnderLockDetector().analyze().structuredViolations;
    }

    private static Violation theFinding() {
        assertEquals(1, findings().size(), findings()::toString);
        return findings().get(0);
    }

    private void underTheDesk(Runnable work) {
        AgentLockHooks.lock(desk);
        try {
            work.run();
        } finally {
            AgentLockHooks.unlock(desk);
        }
    }

    private static void sleep() {
        try {
            AgentSleepHooks.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void takeAudit() {
        AgentLockHooks.lock(audit);
        AgentLockHooks.unlock(audit);
    }

    @Test
    void everyCallThatRunsDependentsIsWatched() {
        for (Call call : Call.values()) {
            uninstall();
            install();
            CompletableFuture<Object> future = new CompletableFuture<>();
            AgentConcurrencyUtilHooks.whenComplete(future, (value, failure) -> takeAudit());
            underTheDesk(() -> call.on.accept(future));

            assertWatched(call);
        }
    }

    private static void assertWatched(Call call) {
        assertEquals("externalLock", theFinding().attributes().get("issue"));
        assertEquals(call.method, theFinding().attributes().get("operation"));
        assertEquals("HIGH", theFinding().severity().name());
        assertTrue(theFinding().attributes().get("location").toString().contains("AgentCompleteUnderLockHooksTest$Call"),
                "the place is the caller's, not the hook's: " + findings());
        assertTrue(theFinding().attributes().get("did").toString()
                .startsWith("a ReentrantLock at AgentCompleteUnderLockHooksTest.takeAudit"), findings()::toString);
    }

    /** Every way to follow a future with a function the completing thread runs. */
    private static List<BiConsumer<CompletableFuture<Object>, Runnable>> followers() {
        CompletableFuture<Object> done = CompletableFuture.completedFuture("other");
        return List.of(
                (f, d) -> AgentConcurrencyUtilHooks.thenApply(f, value -> did(d)),
                (f, d) -> AgentConcurrencyUtilHooks.thenAccept(f, value -> d.run()),
                (f, d) -> AgentConcurrencyUtilHooks.thenRun(f, d),
                (f, d) -> AgentConcurrencyUtilHooks.thenCombine(f, done, (value, other) -> did(d)),
                (f, d) -> AgentConcurrencyUtilHooks.thenAcceptBoth(f, done, (value, other) -> d.run()),
                (f, d) -> AgentConcurrencyUtilHooks.runAfterBoth(f, done, d),
                (f, d) -> AgentConcurrencyUtilHooks.applyToEither(f, new CompletableFuture<>(), value -> did(d)),
                (f, d) -> AgentConcurrencyUtilHooks.acceptEither(f, new CompletableFuture<>(), value -> d.run()),
                (f, d) -> AgentConcurrencyUtilHooks.runAfterEither(f, new CompletableFuture<>(), d),
                (f, d) -> AgentConcurrencyUtilHooks.thenCompose(f, value -> CompletableFuture.completedFuture(did(d))),
                (f, d) -> AgentConcurrencyUtilHooks.handle(f, (value, failure) -> did(d)),
                (f, d) -> AgentConcurrencyUtilHooks.whenComplete(f, (value, failure) -> d.run()),
                (f, d) -> AgentConcurrencyUtilHooks.thenAcceptAsync(f, value -> d.run(), Runnable::run));
    }

    private static Object did(Runnable work) {
        work.run();
        return "done";
    }

    @Test
    void everySynchronousDependentIsWatched() {
        List<BiConsumer<CompletableFuture<Object>, Runnable>> followers = followers();
        for (int i = 0; i < followers.size(); i++) {
            uninstall();
            install();
            CompletableFuture<Object> future = new CompletableFuture<>();
            followers.get(i).accept(future, this::takeAudit);
            underTheDesk(() -> AgentConcurrencyUtilHooks.complete(future, "ok"));

            assertEquals(1, findings().size(), "follower " + i + ": " + findings());
            assertEquals("externalLock", theFinding().attributes().get("issue"));
        }
    }

    @Test
    void aFailureHandlerIsWatched() {
        AgentConcurrencyUtilHooks.exceptionally(confirmation, failure -> {
            sleep();
            return "none";
        });
        underTheDesk(() -> AgentConcurrencyUtilHooks.completeExceptionally(confirmation, new IllegalStateException()));

        assertEquals("blockingCall", theFinding().attributes().get("issue"));
    }

    @Test
    void anotherClassesDependentIsReportedForRunningAtAll() {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, Elsewhere.nothing());
        underTheDesk(() -> AgentConcurrencyUtilHooks.complete(confirmation, "ok"));

        assertEquals("dependentUnderLock", theFinding().attributes().get("issue"));
        assertEquals("MEDIUM", theFinding().severity().name());
        assertEquals("lambda in Elsewhere", theFinding().attributes().get("dependent"));
    }

    @Test
    void aShortFunctionOfTheCompletingClassIsSilent() {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> { });
        underTheDesk(() -> AgentConcurrencyUtilHooks.complete(confirmation, "ok"));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aMonitorCounts() {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> takeAudit());
        Object monitor = new Object();
        synchronized (monitor) {
            try (HeldLocks.Guard held = HeldLocks.holding(monitor)) {
                AgentConcurrencyUtilHooks.complete(confirmation, "ok");
            }
        }

        assertEquals("externalLock", theFinding().attributes().get("issue"));
    }

    @Test
    void aLockSomeoneElseHoldsIsReportedOnceAsTheLockItIs() throws InterruptedException {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> takeAudit());
        audit.lock();
        Thread completer = new Thread(() -> {
            AsyncTestContext before = AsyncTestContext.lend(installed);
            try {
                underTheDesk(() -> AgentConcurrencyUtilHooks.complete(confirmation, "ok"));
            } finally {
                AsyncTestContext.restoreLent(before);
            }
        });
        installed = AsyncTestContext.agentContext();
        completer.start();
        while (!audit.hasQueuedThreads()) {
            Thread.onSpinWait();
        }
        audit.unlock();
        completer.join();

        assertEquals("externalLock", theFinding().attributes().get("issue"));
    }

    private volatile AsyncTestContext installed;

    @Test
    void theCallAfterTheLockIsSilent() {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> takeAudit());
        underTheDesk(() -> { });
        AgentConcurrencyUtilHooks.complete(confirmation, "ok");

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aDependentAnExecutorRunsIsSilent() {
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            AgentConcurrencyUtilHooks.thenAcceptAsync(confirmation, value -> takeAudit(), executor);
            underTheDesk(() -> AgentConcurrencyUtilHooks.complete(confirmation, "ok"));
        }

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aCallThatFindsTheFutureDoneIsSilent() {
        AgentConcurrencyUtilHooks.complete(confirmation, "ok");
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> takeAudit()); // runs here, under nothing
        underTheDesk(() -> {
            AgentConcurrencyUtilHooks.complete(confirmation, "again");
            AgentConcurrencyUtilHooks.cancel(confirmation, true);
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aDependentThatThrowsEndsWhereItThrew() {
        AgentConcurrencyUtilHooks.thenAccept(confirmation, value -> {
            throw new IllegalStateException("no audit");
        });
        underTheDesk(() -> {
            AgentConcurrencyUtilHooks.complete(confirmation, "ok");
            takeAudit();
        });

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void aStageThatRefusesToCompleteThrowsAsItDid() {
        var minimal = (CompletableFuture<Object>) CompletableFuture.completedStage((Object) "ok");
        underTheDesk(() -> assertThrows(UnsupportedOperationException.class,
                () -> AgentConcurrencyUtilHooks.complete(minimal, "ok")));

        assertFalse(AsyncTestContext.completableFutureCompleteUnderLockDetector().analyze().hasIssues());
    }
}

/** A class that follows a future it does not complete, with a function that does next to nothing. */
final class Elsewhere {

    private Elsewhere() {
    }

    static Consumer<Object> nothing() {
        return value -> { };
    }
}
