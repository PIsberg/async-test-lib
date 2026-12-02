package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

/**
 * Detects non-thread-safe collections shared across multiple threads without
 * synchronization.
 *
 * <p>The following standard-library collections are <strong>not thread-safe</strong>
 * and will produce data corruption or {@link java.util.ConcurrentModificationException}
 * when mutated concurrently without synchronization:
 * <ul>
 *   <li>{@code ArrayList}</li>
 *   <li>{@code java.util.HashMap} / {@code java.util.LinkedHashMap}</li>
 *   <li>{@code java.util.HashSet} / {@code java.util.LinkedHashSet}</li>
 *   <li>{@code java.util.LinkedList}</li>
 *   <li>{@code java.util.TreeMap} / {@code java.util.TreeSet}</li>
 *   <li>{@code java.util.ArrayDeque}</li>
 * </ul>
 *
 * <p>Common issues detected:
 * <ul>
 *   <li>Write operations ({@code add}, {@code put}, {@code remove}) from multiple threads</li>
 *   <li>Mixed read-write access without any synchronisation visible to the detector</li>
 *   <li>Structural modifications during concurrent reads</li>
 * </ul>
 *
 * <p>Synchronization awareness is partial. A read or write recorded while the accessing thread
 * holds the collection's own monitor - the {@code synchronized (collection)} idiom, and what {@code
 * Collections.synchronizedList/Map/Set} does internally - counts as guarded, and a collection whose
 * every access was guarded produces no finding. A guard on any other lock counts once the test
 * declares it with {@code AsyncTestContext.holdingLock(...)} or the agent sees it taken. A lock
 * that was never declared is invisible and still fires; treat such a finding as a prompt to verify
 * the synchronization, or to confine the collection to one thread.
 *
 * <p>Thread-safe alternatives:
 * <ul>
 *   <li>{@code java.util.concurrent.ConcurrentHashMap}</li>
 *   <li>{@code java.util.concurrent.CopyOnWriteArrayList} (read-heavy workloads)</li>
 *   <li>{@code java.util.Collections.synchronizedList/Map/Set(...)}</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.SHARED_COLLECTIONS)
 * void testSharedList() {
 *     List<String> shared = new ArrayList<>();
 *     AsyncTestContext.sharedCollectionDetector()
 *         .registerCollection(shared, "item-list", "ArrayList");
 *
 *     shared.add("item");
 *     AsyncTestContext.sharedCollectionDetector()
 *         .recordWrite(shared, "item-list", "add");
 * }
 * }</pre>
 */
public class SharedCollectionDetector extends AbstractInstanceDetector<SharedCollectionDetector.CollectionState> implements RoundScoped {

    static final class CollectionState extends SelfGuard.TrackedInstance {
        final String name;
        final String collectionType;
        final AtomicInteger readCount  = new AtomicInteger(0);
        final AtomicInteger writeCount = new AtomicInteger(0);
        /** Threads that touched the instance in the round in progress; folded at each round start. */
        final Set<Long> readThreads    = ConcurrentHashMap.newKeySet();
        final Set<Long> writeThreads   = ConcurrentHashMap.newKeySet();
        /** The widest single round seen so far, which is what a finding reports. */
        volatile int maxRoundWriters;
        volatile int maxRoundReaders;
        /**
         * Whether some round had exactly one writer and a reader that was not the writer: one
         * thread iterating or reading while another adds is the concurrent-modification race, and
         * a second reader is not needed for it (#1052).
         */
        volatile boolean sawWriterBesideAReader;
        /**
         * The locks every write of the round in progress held, {@code null} before its first
         * write; folded at each round start (#1609).
         */
        final AtomicReference<int @Nullable []> roundWriteLocks = new AtomicReference<>();
        /**
         * Whether some round had two writers whose writes held no lock in common: the
         * concurrent-write finding. Guarded writers beside unguarded readers are a visibility
         * risk instead, which OGNL's HashMapCache, writing under synchronized (cache) after a
         * lock-free get, drew as "DATA CORRUPTION RISK" before (#1609).
         */
        volatile boolean sawUnguardedWrites;

        /** One access whose place in the code was kept: the place, the thread, and what it did. */
        private record Access(SiteCapture.@Nullable Site site, long threadId, boolean write) { }

        /** The first access kept, and one by another thread that can race with it (#1721). */
        private final AtomicReference<@Nullable Access> firstSite = new AtomicReference<>();
        private final AtomicReference<@Nullable Access> secondSite = new AtomicReference<>();

        /**
         * Keeps where the calling thread used the collection, for at most two accesses that can
         * race: two threads, one of them writing. Reading a stack allocates over 1,100 bytes, so
         * nothing is read until the collection was shared unguarded, or once both are kept.
         */
        void noteSite(boolean write) {
            if (!sawUnguardedSharing() || secondSite.get() != null) {
                return;
            }
            long thread = Thread.currentThread().threadId();
            Access first = firstSite.get();
            if (first == null) {
                firstSite.compareAndSet(null, new Access(SiteCapture.capture().orElse(null), thread, write));
            } else if (first.threadId != thread && (first.write || write)) {
                secondSite.compareAndSet(null, new Access(SiteCapture.capture().orElse(null), thread, write));
            }
        }

        /** {@return the kept accesses whose place is known, in the order they were kept} */
        private List<Access> located() {
            List<Access> out = new ArrayList<>();
            for (AtomicReference<@Nullable Access> slot : List.of(firstSite, secondSite)) {
                Access access = slot.get();
                if (access != null && access.site != null) {
                    out.add(access);
                }
            }
            return out;
        }

        /** {@return the kept places, for the finding's {@link Violation}} */
        List<SiteCapture.Site> sites() {
            List<SiteCapture.Site> out = new ArrayList<>();
            for (Access access : located()) {
                if (access.site != null) {
                    out.add(access.site);
                }
            }
            return out;
        }

        /** {@return the report line naming the kept places, empty when none is known} */
        String siteLine() {
            StringBuilder sb = new StringBuilder();
            for (Access access : located()) {
                if (access.site != null) {
                    sb.append(sb.isEmpty() ? SiteCapture.REPORT_LINE : "; ")
                            .append(access.write ? "write " : "read ").append(access.site.render());
                }
            }
            return sb.toString();
        }

        CollectionState(String name, String collectionType) {
            this.name = name;
            this.collectionType = collectionType;
        }

        /**
         * Folds the round in progress into the per-round maxima and starts the next one.
         *
         * <p>Only threads that shared a round can have raced: the harness orders rounds through
         * the runner thread, so a collection written by one thread per round was written
         * sequentially however many rounds there were. Counting across rounds reported "write
         * operations from 240 threads" on a six-thread test, because virtual threads are one per
         * task and every round brought six new ids, and it would report a sequential writer as a
         * race. Called on the runner thread between rounds, when no worker is running, and once
         * more at analysis for the final round.
         */
        void foldRound() {
            int writers = writeThreads.size();
            int readers = readThreads.size();
            int[] writeLocks = roundWriteLocks.getAndSet(null);
            if (writers > 1 && writeLocks != null && writeLocks.length == 0) {
                sawUnguardedWrites = true;
            }
            if (writers > maxRoundWriters) {
                maxRoundWriters = writers;
            }
            if (readers > maxRoundReaders) {
                maxRoundReaders = readers;
            }
            if (writers == 1 && readerBesidesTheWriter()) {
                sawWriterBesideAReader = true;
            }
            writeThreads.clear();
            readThreads.clear();
        }

        /**
         * {@return whether some round, the one in progress included, could make a finding of this
         * collection} A finding needs two writers in one round, or one writer and a reader beside
         * it. Asked of a collected collection only, which records nothing more (#1620).
         */
        boolean couldReport() {
            int writers = writeThreads.size();
            return maxRoundWriters > 1 || sawWriterBesideAReader || writers > 1
                    || (writers == 1 && readerBesidesTheWriter());
        }

        /**
         * Intersects the round's write lockset with the locks the calling thread holds, on the
         * record path of a write. A collapsed set never grows again within the round, so it costs
         * one read after that.
         */
        void noteWriteLocks(Object collection) {
            int[] current = roundWriteLocks.get();
            while (current == null || current.length > 0) {
                int[] next = HeldLocks.intersect(current, collection, true);
                if (roundWriteLocks.compareAndSet(current, next)) {
                    return;
                }
                current = roundWriteLocks.get();
            }
        }

        /** On the runner thread between rounds, so the walk is off the record path. */
        private boolean readerBesidesTheWriter() {
            for (Long reader : readThreads) {
                if (!writeThreads.contains(reader)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Override
    CollectionState newState(Object instance, String label) {
        return new CollectionState(label, instance.getClass().getSimpleName());
    }

    /**
     * Register a collection for monitoring.
     *
     * @param collection     the collection instance
     * @param name           a descriptive label used in reports
     * @param collectionType the concrete type, e.g. "ArrayList" or "HashMap"
     */
    public void registerCollection(Object collection, String name, String collectionType) {
        if (collection == null) return;
        String resolvedType = collectionType != null ? collectionType : collection.getClass().getSimpleName();
        stateFor(collection, name, resolvedType, label -> new CollectionState(label, resolvedType));
    }

    /**
     * Record a read operation ({@code get}, {@code contains}, {@code size}, iteration).
     *
     * <p>A {@code get} or {@code getOrDefault} on a {@link java.util.LinkedHashMap} known to be
     * access-ordered relinks the entry, so it is recorded as a write, in the lockset and in the
     * writer tally alike (#807, #820). Its order is known where {@code java.util} is open to the
     * library, or where the agent saw a woven class build the map; see
     * {@code SelfGuard.relinksOnGet}.
     *
     * @param collection the collection instance
     * @param name       the label (should match registration)
     * @param operation  a short name for the operation, e.g. {@code "get"}
     */
    public void recordRead(Object collection, String name, String operation) {
        if (collection == null) return;
        Object mutex = forwardedUnderAWrapper(collection);
        if (mutex != null) {
            try (HeldLocks.Guard ignored = HeldLocks.holding(mutex)) {
                read(collection, name, operation);
            }
            return;
        }
        read(collection, name, operation);
    }

    private void read(Object collection, String name, String operation) {
        CollectionState state = resolveState(collection, name);
        // A get on an access-ordered LinkedHashMap relinks the entry, so for the lockset it is a
        // write, which a read lock does not guard (#807). containsKey and iteration do not relink.
        boolean relinks = ("get".equals(operation) || "getOrDefault".equals(operation))
                && SelfGuard.relinksOnGet(collection);
        state.noteAccess(collection, relinks);
        // And for the writer tally: counted as a read, two unguarded LRU gets alone in a round
        // made no writer, and the finding needs one (#820).
        if (relinks) {
            state.noteWriteLocks(collection);
            SelfGuard.addThreadId(state.writeThreads, Thread.currentThread().threadId());
            state.writeCount.incrementAndGet();
        } else {
            SelfGuard.addThreadId(state.readThreads, Thread.currentThread().threadId());
            state.readCount.incrementAndGet();
        }
        state.noteSite(relinks);
    }

    /**
     * Record a write operation ({@code add}, {@code put}, {@code remove}, {@code clear}).
     *
     * @param collection the collection instance
     * @param name       the label (should match registration)
     * @param operation  a short name for the operation, e.g. {@code "add"}
     */
    public void recordWrite(Object collection, String name, String operation) {
        if (collection == null) return;
        Object mutex = forwardedUnderAWrapper(collection);
        if (mutex != null) {
            try (HeldLocks.Guard ignored = HeldLocks.holding(mutex)) {
                write(collection, name);
            }
            return;
        }
        write(collection, name);
    }

    private void write(Object collection, String name) {
        CollectionState state = resolveState(collection, name);
        state.noteAccess(collection, true);
        state.noteWriteLocks(collection);
        SelfGuard.addThreadId(state.writeThreads, Thread.currentThread().threadId());
        state.writeCount.incrementAndGet();
        state.noteSite(true);
    }

    /**
     * Per thread, the mutex of the last {@code Collections.synchronized*} wrapper a woven call went
     * through, held weakly (#1610). A stale one answers {@code false} to {@link Thread#holdsLock}
     * and changes nothing.
     */
    private static final ThreadLocal<java.lang.ref.@Nullable WeakReference<Object>> WRAPPER_MUTEX =
            new ThreadLocal<>();

    /** Whether any thread has gone through a wrapper, so a run without one pays no lookup. */
    private static volatile boolean anyWrapperSeen;

    /**
     * Notes that a woven call on a {@code Collections.synchronized*} wrapper is about to run on
     * this thread (#1610). The wrapper's methods enter its mutex inside {@code java.util}, where
     * nothing is woven, so an access the call forwards to a woven class, such as XStream's
     * {@code WeakCache} behind {@code Collections.synchronizedMap}, looked unguarded: "WeakHashMap:
     * write operations from 6 threads". An access recorded while the thread holds that mutex is
     * now recorded with the mutex as a held lock.
     *
     * @param wrapper the wrapper the woven call is made on
     * @since 1.15.0
     */
    @SuppressWarnings("ReferenceEquality") // the same monitor object, not an equal one
    public static void wrapperCallStarting(Object wrapper) {
        if (wrapper == null) return;
        Object mutex = SynchronizedMutexes.mutexOf(wrapper);
        Object monitor = mutex != null ? mutex : wrapper;
        java.lang.ref.WeakReference<Object> last = WRAPPER_MUTEX.get();
        if (last == null || last.get() != monitor) { // NOPMD CompareObjectsWithEquals - the same monitor object
            WRAPPER_MUTEX.set(new java.lang.ref.WeakReference<>(monitor));
        }
        if (!anyWrapperSeen) {
            anyWrapperSeen = true;
        }
    }

    /**
     * {@return the mutex of a wrapper whose call this thread is inside, when the lockset would not
     * see it otherwise, else {@code null}}
     */
    @SuppressWarnings("ReferenceEquality") // the collection is the wrapper's own monitor, or another object
    private static @Nullable Object forwardedUnderAWrapper(Object collection) {
        if (!anyWrapperSeen) {
            return null;
        }
        java.lang.ref.WeakReference<Object> last = WRAPPER_MUTEX.get();
        Object mutex = last == null ? null : last.get();
        if (mutex == null || mutex == collection || !Thread.holdsLock(mutex) || HeldLocks.holds(mutex)) { // NOPMD CompareObjectsWithEquals - the same object
            return null;
        }
        return mutex;
    }

    private CollectionState resolveState(Object collection, String name) {
        return stateFor(collection, name);
    }

    /**
     * A collected collection that no round saw two writers on, or a writer beside a reader, has
     * nothing to report but an activity line, so its state is let go and only counted (#1620). A
     * body that makes and drops collections, a file system's child lists or a parser's buffers,
     * kept one state per collection to the end of the run.
     */
    @Override
    boolean keepsAfterCollection(CollectionState state) {
        return state.couldReport();
    }

    /**
     * Marks the start of a new invocation round.
     *
     * <p>Threads are counted per round from here on: accesses recorded before this call belong
     * to the previous round and are never counted together with the ones that follow, because
     * the harness orders rounds and two accesses from different rounds cannot race. Called by
     * {@code ConcurrencyRunner} before every round; a caller that never calls it measures one
     * round, which is what the manual API did before.
     *
     * @since 1.9.8
     */
    @Override
    public void markInvocationStart() {
        for (CollectionState state : states()) {
            state.foldRound();
        }
    }

    /**
     * Analyse collection usage and return a report.
     *
     * @return the findings this detector collected during the run
     */
    public SharedCollectionReport analyze() {
        SharedCollectionReport report = new SharedCollectionReport();
        long released = releasedStates();
        if (released > 0) {
            report.collectionActivity.put("(collected)", String.format(
                    "%d collection(s) used by one thread each and since collected: not listed", released));
        }

        for (CollectionState state : states()) {
            // The final round has not been folded by a round start.
            state.foldRound();
            int writers = state.maxRoundWriters;
            int readers = state.maxRoundReaders;

            if (writers > 1 && state.sawUnguardedSharing() && state.sawUnguardedWrites) {
                report.concurrentWriteViolations.add(String.format(
                        "%s (%s): write operations from %d threads (writes: %d) — DATA CORRUPTION RISK"
                                + SelfGuard.REPORT_NOTE + "!",
                        state.name, state.collectionType,
                        writers, state.writeCount.get()));
                report.writeSites.add(state);
            } else if (writers > 1 && state.sawUnguardedSharing()) {
                // Every round's writes shared a lock, and some reader held none of it (#1609).
                report.mixedAccessViolations.add(String.format(
                        "%s (%s): written by %d threads under a common lock, read by %d threads without it — VISIBILITY RISK"
                                + SelfGuard.REPORT_NOTE,
                        state.name, state.collectionType, writers, readers));
                report.mixedSites.add(state);
            } else if (writers == 1 && state.sawWriterBesideAReader
                    && state.sawUnguardedSharing()) {
                // One writer and another thread reading in the same round: a reader can see a
                // half-made change, and an iterator fails fast (#1052)
                report.mixedAccessViolations.add(String.format(
                        "%s (%s): written by 1 thread, read by %d threads without visible synchronisation — VISIBILITY RISK"
                                + SelfGuard.REPORT_NOTE,
                        state.name, state.collectionType, readers));
                report.mixedSites.add(state);
            }

            int total = state.readCount.get() + state.writeCount.get();
            if (total > 0) {
                report.collectionActivity.put(state.name, String.format(
                        "reads: %d from %d thread(s), writes: %d from %d thread(s)",
                        state.readCount.get(), readers,
                        state.writeCount.get(), writers));
            }
        }

        if (report.hasIssues()) {
            // The severity the failOn gate read from this text before #801: a marker in it,
            // else the value DetectorDefaultSeverity declared for the detector.
            IssueSeverity severity = IssueSeverity.markedIn(report.toString())
                    .orElse(IssueSeverity.HIGH);
            report.addViolations(report.concurrentWriteViolations, report.writeSites, severity);
            report.addViolations(report.mixedAccessViolations, report.mixedSites, severity);
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    // ---- Report ----------------------------------------------------------------

    /**
     * Report produced by {@link #analyze()}.
     */
    public static class SharedCollectionReport {

        final List<String> concurrentWriteViolations = new ArrayList<>();

        /** The findings as Violations, at the severity the text resolved to (#801). */

        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> mixedAccessViolations     = new ArrayList<>();
        final Map<String, String>    collectionActivity        = new ConcurrentHashMap<>();

        /** The collection behind each finding of the list above it, by index: where it was used. */
        private final List<CollectionState> writeSites = new ArrayList<>();
        private final List<CollectionState> mixedSites = new ArrayList<>();

        private void addViolations(List<String> findings, List<CollectionState> states, IssueSeverity severity) {
            for (int i = 0; i < findings.size(); i++) {
                structuredViolations.add(new Violation("SharedCollections", severity,
                        findings.get(i), states.get(i).sites(), Map.of(), Instant.now()));
            }
        }

        /** Each finding, with the line saying where its collection was used below it when known. */
        private static void print(StringBuilder sb, List<String> findings, List<CollectionState> states) {
            for (int i = 0; i < findings.size(); i++) {
                sb.append("    - ").append(findings.get(i)).append("\n");
                String sites = states.get(i).siteLine();
                if (!sites.isEmpty()) {
                    sb.append("      ").append(sites).append("\n");
                }
            }
        }

        /**
         * Returns {@code true} when any concurrent-access violations were detected.
         *
         * @return {@code true} when this detector recorded something worth reporting
         */
        public boolean hasIssues() {
            return !concurrentWriteViolations.isEmpty() || !mixedAccessViolations.isEmpty();
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("SHARED COLLECTION ISSUES DETECTED:\n");

            if (!concurrentWriteViolations.isEmpty()) {
                sb.append("  Concurrent Write Violations (data corruption risk):\n");
                print(sb, concurrentWriteViolations, writeSites);
            }

            if (!mixedAccessViolations.isEmpty()) {
                sb.append("  Mixed Read-Write Violations (visibility risk):\n");
                print(sb, mixedAccessViolations, mixedSites);
            }

            if (!collectionActivity.isEmpty()) {
                sb.append("  Collection Activity:\n");
                for (Map.Entry<String, String> e : collectionActivity.entrySet()) {
                    sb.append("    - ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
                }
            }

            if (!hasIssues()) {
                sb.append("  No issues detected.\n");
            }

            sb.append("""
  Why: ArrayList, HashMap, and similar collections are explicitly not thread-safe. Concurrent writes corrupt
       internal array pointers and size counters, causing ArrayIndexOutOfBoundsException, infinite loops inside
       HashMap.get(), or silently lost entries — bugs that appear non-deterministically and are hard to reproduce.
  Fix:
    - Drop-in concurrent replacements: ConcurrentHashMap, ConcurrentLinkedQueue, CopyOnWriteArrayList
    - Wrapper (coarse-grained): Collections.synchronizedList/Map/Set — remember to lock the collection during iteration
    - Thread-confined: only access the collection from one thread; pass results between threads via a queue\
""");
            return sb.toString();
        }
    }
}
