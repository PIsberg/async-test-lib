package se.deversity.asynctest.agent;

import java.util.Date;
import java.time.Duration;
import java.util.Locale;
import java.util.List;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;

import se.deversity.asynctest.agent.SubstitutionTable.Entry;

/** The rows for threads and what they wait on: locks, monitors, conditions, {@code Thread} itself and the static calls. */
final class ThreadSubstitutionTable {

    private ThreadSubstitutionTable() {
    }

    /**
     * The lock table. {@code java.util.concurrent.locks.Lock} is an interface whose implementations
     * live in {@code java.util.concurrent.locks}, where nothing is woven, so the call site is the
     * only place a lock acquisition can be observed at all.
     */
    static final List<Entry> LOCK_ENTRIES = List.of(
            Entry.call(Lock.class, "lock", "lock").namingItsPlace(),
            Entry.call(Lock.class, "lockInterruptibly", "lockInterruptibly").namingItsPlace(),
            Entry.call(Lock.class, "tryLock", "tryLock").namingItsPlace(),
            Entry.call(Lock.class, "tryLock", "tryLock", long.class, TimeUnit.class).namingItsPlace(),
            Entry.call(Lock.class, "unlock", "unlock"),
            // Condition.await and signal are in MONITOR_ENTRIES (#1255): a loop around an await
            // needs the back-edge hook, and that table is the only one that carries it.
            // The views. Resolving readLock()/writeLock() at the call site is the only place the
            // owner and its view are both in hand; the hooks remember the pair so that acquiring
            // a view records the owner, in shared mode for the read side. The concrete class
            // declares covariant return types, so it needs its own pair of entries.
            Entry.view(ReadWriteLock.class, "readLock", "readLock", Lock.class),
            Entry.view(ReadWriteLock.class, "writeLock", "writeLock", Lock.class),
            Entry.view(ReentrantReadWriteLock.class, "readLock", "readLock",
                    ReentrantReadWriteLock.ReadLock.class),
            Entry.view(ReentrantReadWriteLock.class, "writeLock", "writeLock",
                    ReentrantReadWriteLock.WriteLock.class),
            // StampedLock implements no locking interface and hands back a long, so the concrete
            // class anchors every entry; the hooks record the lock object itself, exclusive for a
            // write stamp and shared for a read stamp. An optimistic read holds nothing a lockset
            // could record, so tryOptimisticRead and validate record nothing there: they mark the
            // start and the outcome of a speculation in the telemetry stream instead (#740).
            Entry.call(StampedLock.class, "writeLock", "writeLock"),
            Entry.call(StampedLock.class, "readLock", "readLock"),
            Entry.call(StampedLock.class, "writeLockInterruptibly", "writeLockInterruptibly"),
            Entry.call(StampedLock.class, "readLockInterruptibly", "readLockInterruptibly"),
            Entry.call(StampedLock.class, "tryWriteLock", "tryWriteLock"),
            Entry.call(StampedLock.class, "tryReadLock", "tryReadLock"),
            Entry.call(StampedLock.class, "tryWriteLock", "tryWriteLock", long.class, TimeUnit.class),
            Entry.call(StampedLock.class, "tryReadLock", "tryReadLock", long.class, TimeUnit.class),
            Entry.call(StampedLock.class, "unlockWrite", "unlockWrite", long.class),
            Entry.call(StampedLock.class, "unlockRead", "unlockRead", long.class),
            Entry.call(StampedLock.class, "unlock", "unlock", long.class),
            Entry.call(StampedLock.class, "tryConvertToWriteLock", "tryConvertToWriteLock", long.class),
            Entry.call(StampedLock.class, "tryConvertToReadLock", "tryConvertToReadLock", long.class),
            Entry.call(StampedLock.class, "tryConvertToOptimisticRead", "tryConvertToOptimisticRead",
                    long.class),
            Entry.call(StampedLock.class, "tryOptimisticRead", "tryOptimisticRead"),
            // A validate whose answer is popped, lock.validate(stamp); as a statement, means the
            // reads it judged are used whatever it said: the discard hook reports a refuted one
            // (#823), the same lookahead as the queue offers.
            Entry.call(StampedLock.class, "validate", "validate", long.class)
                    .whenResultDiscarded("validateResultDiscarded"),
            Entry.view(StampedLock.class, "asReadLock", "asReadLock", Lock.class),
            Entry.view(StampedLock.class, "asWriteLock", "asWriteLock", Lock.class),
            // Its views are the two above; the hook remembers them with the StampedLock as owner
            // before the woven readLock()/writeLock() on the view can name the view instead (#1498).
            Entry.view(StampedLock.class, "asReadWriteLock", "asReadWriteLock", ReadWriteLock.class));

    /**
     * The monitor table: {@code Object.wait}, {@code notify} and {@code notifyAll} (#694), and
     * {@code Condition.await} and {@code signal} (#1048, #1255).
     *
     * <p>The five {@code Object} methods are {@code final}, so a call site carrying one of these
     * names and descriptors is that method whatever owner it was compiled against, and every
     * resolvable owner is assignable to the entry's type; a {@code Condition} call is matched by
     * assignability to the interface, as every other interface entry is. The hooks record on
     * {@code MissedSignalDetector} and {@code ConditionVariableDetector}, which until this table
     * existed could only judge what the body said about itself. Each wait and await carries the
     * loop back-edge hook, because the loop around a wait is what separates the idiom from the bug.
     */
    static final List<Entry> MONITOR_ENTRIES = List.of(
            Entry.call(Object.class, "wait", "monitorWait").whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "wait", "monitorWait", long.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "wait", "monitorWait", long.class, int.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Object.class, "notify", "monitorNotify"),
            Entry.call(Object.class, "notifyAll", "monitorNotifyAll"),
            // Condition.await lets the condition's lock go for the wait, as Object.wait lets a
            // monitor go; the hooks tell a controlled schedule so (#1048). Its awaits carry the
            // same back-edge hook and its signals are recorded like notify, so
            // ConditionVariableDetector judges them by MissedSignalDetector's rule (#1255). They
            // moved here from LOCK_ENTRIES: a second table with a back-edge hook would buffer every
            // class twice and share this table's index of waiting methods.
            Entry.call(Condition.class, "await", "conditionAwait").whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "await", "conditionAwait", long.class, TimeUnit.class)
                    .whenResultTested("conditionAwaitResultTested")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitNanos", "conditionAwaitNanos", long.class)
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitUninterruptibly", "conditionAwaitUninterruptibly")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "awaitUntil", "conditionAwaitUntil", Date.class)
                    .whenResultTested("conditionAwaitResultTested")
                    .whenInsideLoop("loopBackEdge"),
            Entry.call(Condition.class, "signal", "conditionSignal"),
            Entry.call(Condition.class, "signalAll", "conditionSignalAll"));

    /**
     * {@code Object.wait} for a controlled schedule alone, woven when {@link #MONITOR_ENTRIES} is not: with
     * {@code fields=true} or {@code arrays=true} and without {@code collections=true}. Those modes weave
     * monitor entries, so the schedule must hear that a waiter let its monitor go (#2218).
     */
    static final List<Entry> WAIT_ENTRIES = List.of(
            Entry.call(Object.class, "wait", "scheduledWait"),
            Entry.call(Object.class, "wait", "scheduledWait", long.class),
            Entry.call(Object.class, "wait", "scheduledWait", long.class, int.class));

    /**
     * The static table: calls a detector's input maps onto that are not invoked on a receiver.
     *
     * <p>{@code Thread.sleep} is the reason this path exists. Whether a sleep is a bug depends
     * entirely on whether a lock was held, which the lockset already knows and a stack trace
     * never did, so the two halves only had to be introduced.
     */
    static final List<Entry> STATIC_ENTRIES = List.of(
            Entry.staticCall(Thread.class, "sleep", "sleep", long.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            // The Duration form is what new code writes since JDK 19, and the two-argument form
            // is the older precision variant. Both were unwoven while the plain long was woven,
            // so a sleep holding a monitor was invisible purely because of how its duration was
            // spelled (#440). The conditional-hook path generalises without change: the weaver
            // derives the monitor-taking descriptor by appending Object to the entry's own
            // parameters, so each needs only its sleepHoldingMonitor overload to exist.
            Entry.staticCall(Thread.class, "sleep", "sleep", Duration.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            Entry.staticCall(Thread.class, "sleep", "sleep", long.class, int.class)
                    .whenSynchronized("sleepHoldingMonitor"),
            // A park keeps every lock its thread holds, and returns at once while an interrupt is set (#2331).
            Entry.staticCall(LockSupport.class, "park", "park"),
            Entry.staticCall(LockSupport.class, "park", "park", Object.class),
            Entry.staticCall(LockSupport.class, "parkNanos", "parkNanos", long.class),
            Entry.staticCall(LockSupport.class, "parkNanos", "parkNanos", Object.class, long.class),
            Entry.staticCall(LockSupport.class, "parkUntil", "parkUntil", long.class),
            Entry.staticCall(LockSupport.class, "parkUntil", "parkUntil", Object.class, long.class),
            // Process-global state every thread reads: a system property and the two JVM
            // defaults, which nothing else in the library covered. Each hook records the write
            // with the locks the thread holds, then performs it.
            Entry.staticCall(System.class, "setProperty", "systemSetProperty", String.class,
                    String.class),
            Entry.staticCall(System.class, "clearProperty", "systemClearProperty", String.class),
            Entry.staticCall(Locale.class, "setDefault", "localeSetDefault", Locale.class),
            Entry.staticCall(Locale.class, "setDefault", "localeSetDefault", Locale.Category.class,
                    Locale.class),
            Entry.staticCall(java.util.TimeZone.class, "setDefault", "timeZoneSetDefault",
                    java.util.TimeZone.class));

    /**
     * The explicit-GC table.
     *
     * <p>{@code System.gc()} is the second user of the static path and the argument for having
     * built it rather than special-casing one call: one more table entry, no more mechanism. It
     * takes no arguments and returns nothing, which makes it the simplest substitution here.
     *
     * <p>{@code Runtime.getRuntime().gc()} is the same request spelled as an {@code invokevirtual}
     * on a receiver, so it is a receiver entry whose hook takes the {@code Runtime} first (#1179).
     * Without it the same collection was reported or not depending on how it was written.
     */
    static final List<Entry> GC_ENTRIES = List.of(
            Entry.staticCall(System.class, "gc", "gc"),
            Entry.call(Runtime.class, "gc", "runtimeGc"));

    /**
     * The thread table: {@link Thread#start()}, {@link Thread#join()}, {@link Thread#isAlive()}
     * and {@link Thread#setDaemon(boolean)}, the two other ways to start a thread,
     * {@link Thread.Builder#start(Runnable)} and {@link Thread#startVirtualThread(Runnable)}, and
     * the builder calls that decide and construct, {@link Thread.Builder.OfPlatform#daemon},
     * {@link Thread.Builder#unstarted(Runnable)} and {@link Thread.Builder#factory()}, and
     * {@link java.util.concurrent.ThreadFactory#newThread(Runnable)}.
     *
     * <p>Every {@code join} overload is {@code final} on {@code Thread}, and so is
     * {@code isAlive}, so the call site names the method whatever type it was compiled against.
     * The joins exist for the happens-before model: a returned join orders the finished thread
     * before the joiner, and an {@code isAlive} that returned {@code false}, or a {@code getState}
     * that returned {@code TERMINATED}, does the same for a parent that polls instead of joining (#834). {@code Thread.Builder} is sealed to the JDK's
     * two builders, whose {@code start} is {@code unstarted} followed by {@code start}, which is
     * what the hook does in between (#834). A platform builder applies its {@code daemon}
     * decision inside {@code unstarted}, where nothing is woven, so the hooks carry a woven
     * decision from the builder to the thread themselves (#737); every builder method returns the
     * builder, so the substitutions return what the call returned. A builder's factory makes its
     * threads inside the JDK too, so the factory a woven {@code factory()} returns is remembered,
     * and a woven {@code newThread} on it marks the thread it made as a woven {@code unstarted}
     * does (#856); a {@code newThread} on any other factory is only performed. A
     * {@code setContextClassLoader} is where a task that leaves its thread changed did it (#2326). The threads a woven
     * {@code new Thread} constructs are marked by {@link ThreadConstructionWeaver}, which travels
     * with this table.
     */
    static final List<Entry> THREAD_ENTRIES = List.of(
            Entry.call(Thread.class, "start", "threadStart"),
            Entry.call(Thread.class, "join", "threadJoin"),
            Entry.call(Thread.class, "join", "threadJoin", long.class),
            Entry.call(Thread.class, "join", "threadJoin", long.class, int.class),
            Entry.call(Thread.class, "join", "threadJoin", Duration.class),
            Entry.call(Thread.class, "isAlive", "threadIsAlive"),
            Entry.call(Thread.class, "getState", "threadGetState"),
            Entry.call(Thread.class, "interrupt", "threadInterrupt"),
            Entry.call(Thread.class, "isInterrupted", "threadIsInterrupted"),
            Entry.call(ThreadGroup.class, "interrupt", "threadGroupInterrupt"),
            Entry.call(Thread.Builder.class, "start", "threadBuilderStart", Runnable.class),
            Entry.staticCall(Thread.class, "startVirtualThread", "threadStartVirtual",
                    Runnable.class),
            Entry.call(Thread.class, "setDaemon", "threadSetDaemon", boolean.class),
            Entry.call(Thread.class, "setContextClassLoader", "threadSetContextClassLoader", ClassLoader.class),
            Entry.call(ClassLoader.class, "loadClass", "loadClass", String.class),
            Entry.staticCall(Class.class, "forName", "classForName", String.class, boolean.class, ClassLoader.class),
            Entry.call(Runtime.class, "addShutdownHook", "addShutdownHook", Thread.class),
            Entry.call(Runtime.class, "removeShutdownHook", "removeShutdownHook", Thread.class),
            Entry.call(Thread.Builder.OfPlatform.class, "daemon", "threadBuilderDaemon",
                    boolean.class),
            Entry.call(Thread.Builder.OfPlatform.class, "daemon", "threadBuilderDaemon"),
            Entry.call(Thread.Builder.class, "unstarted", "threadBuilderUnstarted",
                    Runnable.class),
            Entry.call(Thread.Builder.class, "factory", "threadBuilderFactory"),
            Entry.call(ThreadFactory.class, "newThread",
                    "threadFactoryNewThread", Runnable.class));
}
