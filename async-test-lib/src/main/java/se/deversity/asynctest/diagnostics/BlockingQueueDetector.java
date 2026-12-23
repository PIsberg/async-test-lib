package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.DetectorFailurePolicy;
import se.deversity.asynctest.report.Violation;
import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;

import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

/**
 * Detects BlockingQueue misuse patterns in concurrent code.
 * 
 * Common BlockingQueue issues detected:
 * - Dropped elements: offer() returned false and the caller discarded the result. A rejected
 *   offer the caller checked is backpressure and is only counted; one the caller popped is a finding
 * - Queue saturation: queue fills up faster than consumers can process
 * - Unbounded queue growth: no capacity limits leading to memory issues
 * - Producer/consumer imbalance: producers outpacing consumers or vice versa
 * - Timeout misuse: using blocking methods without proper timeout handling
 * - Check-then-act (#1249): with the agent attached, {@code if (!queue.isEmpty()) queue.remove()}
 *   or a {@code peek} then {@code remove} or {@code element} on a thread-safe queue, when another
 *   thread took the head the check saw before this thread's act. The remove then throws
 *   {@code NoSuchElementException} on the last element, or takes one the check never saw. Graded
 *   PROMPT: the agent sees the interleaving, not whether the act relied on the check. A
 *   {@code poll} after the check whose result is tested for null is the safe form and consumes it;
 *   one whose result the call site dereferences untested is judged as a remove (#1278).
 * 
 * Usage:
 * <pre>{@code
 * @AsyncTest(threads = 4, includes = DetectorType.BLOCKING_QUEUE)
 * void testQueueUsage() {
 *     BlockingQueue<String> queue = new ArrayBlockingQueue<>(10);
 *     AsyncTestContext.blockingQueueDetector()
 *         .registerQueue(queue, "work-queue", 10);
 *     
 *     // Producer
 *     boolean added = queue.offer("item");
 *     AsyncTestContext.blockingQueueDetector()
 *         .recordOffer(queue, "work-queue", added);
 *     
 *     // Consumer
 *     String item = queue.poll();
 *     AsyncTestContext.blockingQueueDetector()
 *         .recordPoll(queue, "work-queue", item != null);
 * }
 * }</pre>
 */
public class BlockingQueueDetector extends AbstractInstanceDetector<BlockingQueueDetector.QueueState> {

    /** The capacity of a queue with no bound, and the value {@code registerQueue} documents. */
    private static final int UNBOUNDED = -1;

    static final class QueueState {
        final String name;
        final BlockingQueue<?> queue;
        // Declared by registerQueue, or inferred by observeQueue from the queue itself. Mutable
        // because the inference only converges as observations arrive, and because a reading
        // taken while another thread was mid-operation can understate it by an element.
        final AtomicInteger capacity;
        final AtomicInteger offerCount = new AtomicInteger(0);
        final AtomicInteger pollCount = new AtomicInteger(0);
        final AtomicInteger offerSuccessCount = new AtomicInteger(0);
        final AtomicInteger offerFailureCount = new AtomicInteger(0);
        // The subset of offerFailureCount whose boolean the caller never read. The agent tells
        // the two apart from the bytecode (#454); a manual recorder says so explicitly.
        final AtomicInteger discardedRejectionCount = new AtomicInteger(0);
        /** Where the first dropped element was offered, for the report (#1727); null until one is. */
        volatile SiteCapture.@Nullable Site droppedAt;
        final AtomicInteger pollSuccessCount = new AtomicInteger(0);
        final AtomicInteger pollFailureCount = new AtomicInteger(0);
        final AtomicInteger putCount = new AtomicInteger(0);
        final AtomicInteger takeCount = new AtomicInteger(0);
        // Atomic accumulate, not a volatile read-modify-write. Worker threads record sizes
        // concurrently, and `v = Math.max(v, size)` over a volatile is a lost-update race: two
        // threads read the same high-water mark and the larger write loses to the smaller. That
        // under-reports the peak, which is the single number saturation gates on — so the race
        // could suppress the one finding this detector still treats as an issue.
        final AtomicInteger maxObservedSize = new AtomicInteger(0);
        final AtomicInteger minObservedSize = new AtomicInteger(Integer.MAX_VALUE);

        QueueState(BlockingQueue<?> queue, String name, int capacity) {
            this.queue = queue;
            this.name = name;
            this.capacity = new AtomicInteger(capacity);
        }
    }

    private volatile boolean enabled = true;

    /**
     * The queue state this thread most recently recorded an offer against, so that a following
     * {@link #recordOfferResultDiscarded} can be attributed to it.
     *
     * <p>Per thread because the correlation is per thread: the agent emits the discarded call in
     * place of the {@code POP} that follows the offer, on the thread that made it, with nothing
     * in between. Overwritten by every offer, so a result that was checked leaves the previous
     * state in the slot until the next offer replaces it; nothing reads the slot except the
     * discarded call, which clears it.
     */
    // Per detector on purpose: each run gets a fresh one, so a run never sees another's entries.
    @SuppressWarnings("ThreadLocalUsage")
    private final ThreadLocal<QueueState> lastOffer = new ThreadLocal<>();

    /**
     * Register a BlockingQueue for monitoring.
     * 
     * @param queue the BlockingQueue to monitor
     * @param name a descriptive name for reporting
     * @param capacity the queue capacity (-1 for unbounded)
     */
    public void registerQueue(BlockingQueue<?> queue, String name, int capacity) {
        // First registration wins: re-registering a subject must not discard what has
        // been observed about it. An @AsyncTest body runs once per thread, so a consumer
        // registering inside it registers once per worker.
        if (!enabled || queue == null) {
            return;
        }
        stateFor(queue, name, "queue", label -> new QueueState(queue, label, capacity));
    }

    /**
     * Registers a queue nobody instrumented, reading its capacity off the queue itself.
     *
     * <p>Called by the agent's woven {@code offer}, {@code poll} and {@code put} hooks. A
     * {@link BlockingQueue} states its bound only indirectly, as
     * {@code remainingCapacity() + size()}, and those two reads are not taken together: a
     * concurrent operation between them can shift the sum by an element in either direction.
     * Under-reading the bound is the dangerous direction, because saturation is a comparison
     * against it and a bound one too small invents a finding. Keeping the widest reading is
     * therefore the conservative choice, and it is also what leaves an explicit
     * {@link #registerQueue} authoritative.
     *
     * <p>A {@code remainingCapacity()} of {@link Integer#MAX_VALUE} is the absence of a bound
     * rather than a very large one - it is what every unbounded {@code LinkedBlockingQueue}
     * reports - so it is recorded as unbounded, and an unbounded queue cannot saturate.
     *
     * @param queue the queue the woven call site is about to operate on
     * @since 1.11.1
     */
    public void observeQueue(BlockingQueue<?> queue) {
        if (!enabled || queue == null) {
            return;
        }
        int observed = observedCapacityOf(queue);
        QueueState state = trackedState(queue);
        if (state == null) {
            state = stateFor(queue, null, "queue", label -> new QueueState(queue, label, observed));
        }
        state.capacity.accumulateAndGet(observed, BlockingQueueDetector::widerBound);
    }

    /** How many times a capacity read is retried before its inconsistency is accepted. */
    private static final int COHERENT_READ_ATTEMPTS = 3;

    /**
     * {@return the bound a queue reports about itself, or {@code -1} when it has none}
     *
     * <p>A {@link BlockingQueue} states its bound only as {@code remainingCapacity() + size()},
     * and those are two reads. An operation landing between them shifts the sum by an element,
     * so the pair is bracketed by a second {@code size()} and retried when the two disagree: a
     * coherent pair is one where nothing changed the queue around the read of the other half.
     *
     * <p>Both directions of an incoherent read do damage, and the one this guards against is the
     * quiet one. An under-read invents a finding, which is loud and gets investigated. An
     * over-read is permanent, because {@link #widerBound} keeps the larger value, and it silences
     * saturation for the rest of the run: a queue of three read as four needs a high-water mark of
     * 3.6 to count as saturated and can never reach it. Since saturation is the only signal
     * {@code BlockingQueueReport.hasIssues} gates on for a queue with no dropped elements, one
     * straddled read turns the detector off for that queue and nothing says so. Four threads
     * offering to a bounded queue of three reproduced that about once in a hundred runs.
     *
     * <p>Capacity is immutable for every JDK bounded queue, so a coherent reading is the answer
     * rather than a sample of one. After {@value #COHERENT_READ_ATTEMPTS} attempts the last sum is
     * used anyway: persistent incoherence needs a modification inside every attempt, and the
     * fallback keeps the old conservative behaviour rather than inventing a narrower bound.
     *
     * @param queue the queue to ask
     */
    private static int observedCapacityOf(BlockingQueue<?> queue) {
        long bound = 0;
        for (int attempt = 0; attempt < COHERENT_READ_ATTEMPTS; attempt++) {
            int before = queue.size();
            bound = (long) queue.remainingCapacity() + before;
            if (queue.size() == before) {
                break;
            }
        }
        return bound >= Integer.MAX_VALUE ? UNBOUNDED : (int) bound;
    }

    /** Unbounded beats any bound; between two bounded readings the wider one is the safer. */
    private static int widerBound(int current, int observed) {
        if (current == UNBOUNDED || observed == UNBOUNDED) {
            return UNBOUNDED;
        }
        return Math.max(current, observed);
    }

    /**
     * Record an offer() call.
     * 
     * @param queue the queue being recorded, tracked by identity
     * @param name the queue name (should match registration)
     * @param success true if offer succeeded, false if queue was full
     */
    public void recordOffer(BlockingQueue<?> queue, String name, boolean success) {
        if (!enabled || queue == null) {
            return;
        }
        QueueState state = trackedState(queue);
        lastOffer.set(state);
        if (state != null) {
            state.offerCount.incrementAndGet();
            if (success) {
                state.offerSuccessCount.incrementAndGet();
            } else {
                state.offerFailureCount.incrementAndGet();
            }
            updateSizeState(state);
        }
    }

    /**
     * Records that the caller discarded the result of the offer this thread recorded last.
     *
     * <p>Called by the agent immediately after {@link #recordOffer}: the weaver substitutes the
     * call for the {@code POP} that follows an {@code offer} whose boolean nobody read, so the two
     * are adjacent on one thread by construction. A manual recorder mirrors that sequence,
     * {@code recordOffer(q, name, added)} then {@code recordOfferResultDiscarded(added)}, and a
     * call with no offer recorded on this thread records nothing.
     *
     * <p>This is the fact {@link #recordOffer} cannot carry. A {@code false} the caller inspected
     * is backpressure working and stays a count; a {@code false} the caller popped is an element
     * dropped with nothing in the program knowing, which is the one rejected offer this detector
     * treats as a finding (#454). A discarded {@code true} is the commonest shape in production,
     * offering into a queue with room and not caring, and adds nothing.
     *
     * @param success what the offer returned
     * @since 1.11.1
     */
    public void recordOfferResultDiscarded(boolean success) {
        if (!enabled) {
            return;
        }
        QueueState state = lastOffer.get();
        lastOffer.set(null);
        if (state != null && !success && state.discardedRejectionCount.incrementAndGet() == 1) {
            // Once per queue, and only for a drop, which is already a finding: the stack read
            // costs nothing on the offers that work (#1727).
            state.droppedAt = SiteCapture.capture().orElse(null);
        }
    }

    /**
     * Record a poll() call.
     * 
     * @param queue the queue being recorded, tracked by identity
     * @param name the queue name (should match registration)
     * @param success true if poll returned an element, false if queue was empty
     */
    public void recordPoll(BlockingQueue<?> queue, String name, boolean success) {
        if (!enabled || queue == null) {
            return;
        }
        agentPolled(queue);
        QueueState state = trackedState(queue);
        if (state != null) {
            state.pollCount.incrementAndGet();
            if (success) {
                state.pollSuccessCount.incrementAndGet();
            } else {
                state.pollFailureCount.incrementAndGet();
            }
            updateSizeState(state);
        }
    }

    /**
     * Record a put() call (blocking insert).
     * 
     * @param queue the queue being recorded, tracked by identity
     * @param name the queue name (should match registration)
     */
    public void recordPut(BlockingQueue<?> queue, String name) {
        if (!enabled || queue == null) {
            return;
        }
        QueueState state = trackedState(queue);
        if (state != null) {
            state.putCount.incrementAndGet();
            updateSizeState(state);
        }
    }

    /**
     * Record a take() call (blocking retrieval).
     * 
     * @param queue the queue being recorded, tracked by identity
     * @param name the queue name (should match registration)
     */
    public void recordTake(BlockingQueue<?> queue, String name) {
        if (!enabled || queue == null) {
            return;
        }
        agentPolled(queue);
        QueueState state = trackedState(queue);
        if (state != null) {
            state.takeCount.incrementAndGet();
            updateSizeState(state);
        }
    }

    /**
     * Declares that the calling thread works for this run without being one of its workers: the body
     * started it, or it runs a task the body submitted (#2277). A bounded queue such a thread fills is
     * backpressure at work, so its calls do not raise the high-water mark, nor do those a test records by
     * hand on such a thread later; a worker that takes from the queue still does. A check made in one
     * task says nothing about the next one on the same thread.
     *
     * @param task the id of the task the thread runs, 0 for a started thread that runs none, or a
     *             negative number when the work cannot be told from other work on the thread
     * @return this detector, to record on
     * @since 1.17.0
     */
    @org.apiguardian.api.API(status = org.apiguardian.api.API.Status.INTERNAL, since = "1.17.0")
    public BlockingQueueDetector onHelperThread(long task) {
        HeadCheck check = headChecks.get();
        check.helper = true;
        if (task < 0L || check.task != task) {
            check.task = task;
            check.clear();
        }
        return this;
    }

    private void updateSizeState(QueueState state) {
        if (headChecks.get().helper) {
            return;
        }
        int size = state.queue.size();
        state.maxObservedSize.accumulateAndGet(size, Math::max);
        state.minObservedSize.accumulateAndGet(size, Math::min);
    }

    // ---- Check-then-act on a thread-safe queue (#1249) -------------------------------------

    /** The calling thread's last non-empty check on a queue, waiting for the act that relies on it. */
    private static final class HeadCheck {
        @Nullable Queue<?> queue;
        @Nullable Object head;
        boolean peek;
        int round;
        /** Whether the thread is no worker of the run, and which task it ran at its last call. */
        boolean helper;
        long task;

        void clear() {
            queue = null;
            head = null;
        }
    }

    /**
     * Each thread's pending check. Per detector, so per run: a check left pending when a run ends
     * goes with the run's detector and cannot pair with the next run's act.
     */
    private final ThreadLocal<HeadCheck> headChecks = ThreadLocal.withInitial(HeadCheck::new);

    /** One queue whose checks another thread's take overtook. */
    private static final class Overtaken {
        final String label;
        final AtomicInteger count = new AtomicInteger();
        final Set<String> threadNames = ConcurrentHashMap.newKeySet();
        final Set<String> operations = ConcurrentHashMap.newKeySet();

        Overtaken(String label) {
            this.label = label;
        }
    }

    private final Map<IdentityKey, Overtaken> overtaken = new ConcurrentHashMap<>();
    private final UnnamedLabels unnamedLabels = new UnnamedLabels();

    /**
     * Records the check half of a check-then-act the agent saw on a thread-safe queue: a woven
     * {@code isEmpty} that answered no, or a {@code peek}, with the head the queue held then.
     *
     * <p>Called by the agent's queue hooks, never by a test body. A {@code null} head, an empty
     * queue, clears the thread's pending check, since nothing a later act takes can rely on it.
     *
     * @param queue the queue, a {@code BlockingQueue} or another {@code java.util.concurrent} queue
     * @param head  the head when the check was made, {@code null} when the queue was empty
     * @param peek  whether the check was {@code peek}, for the report; {@code isEmpty} otherwise
     * @since 1.14.3
     */
    public void agentHeadCheck(Queue<?> queue, @Nullable Object head, boolean peek) {
        if (!enabled || queue == null) {
            return;
        }
        HeadCheck check = headChecks.get();
        if (head == null) {
            check.clear();
            return;
        }
        check.queue = queue;
        check.head = head;
        check.peek = peek;
        check.round = SelfGuard.RoundThreads.roundNow();
    }

    /**
     * Records the act half: a woven {@code remove()} or {@code element()} on {@code queue}. It is
     * judged against the thread's pending check on the same queue, in the same round: the act read
     * or took a different element than the head the check saw, and that head is no longer in the
     * queue, so another thread took it in between. A head still in the queue was overtaken by an
     * insertion ahead of it (a priority queue, a deque's {@code push}), which leaves the check true.
     * A {@code remove} consumes the check; an {@code element} that read the checked head leaves it
     * pending for the {@code remove} that usually follows.
     *
     * @param queue   the queue acted on
     * @param taken   what the act returned, {@code null} when it threw {@code NoSuchElementException}
     * @param element whether the act was {@code element}; {@code remove} otherwise
     * @since 1.14.3
     */
    public void agentHeadTaken(Queue<?> queue, @Nullable Object taken, boolean element) {
        judgeAct(queue, taken, element, element ? "element" : "remove");
    }

    /**
     * Records an unchecked {@code poll} as the act half (#1278): a woven {@code poll} whose result
     * the call site dereferences without testing it for {@code null}, so it relies on the check
     * as a {@code remove} does, and is judged as {@link #agentHeadTaken} judges one. A poll whose
     * result is tested goes to {@link #agentPolled} instead, which is the safe form.
     *
     * @param queue the queue acted on
     * @param taken what the poll returned, {@code null} when the queue was empty
     * @since 1.15.0
     */
    public void agentUncheckedPoll(Queue<?> queue, @Nullable Object taken) {
        judgeAct(queue, taken, false, "poll");
    }

    @SuppressWarnings("ReferenceEquality") // one queue and one element, by identity
    private void judgeAct(Queue<?> queue, @Nullable Object taken, boolean element, String act) {
        if (!enabled || queue == null) {
            return;
        }
        HeadCheck check = headChecks.get();
        if (check.queue != queue) { // NOPMD CompareObjectsWithEquals - one queue, by identity
            return;
        }
        Object head = check.head;
        if (element && taken == head) { // NOPMD CompareObjectsWithEquals - the element itself
            return;
        }
        boolean peek = check.peek;
        int round = check.round;
        check.clear();
        if (taken == head // NOPMD CompareObjectsWithEquals - the element itself
                || round != SelfGuard.RoundThreads.roundNow()
                || queue.contains(head)) {
            return;
        }
        Overtaken state = overtaken.get(new IdentityKey(queue));
        if (state == null) {
            String label = unnamedLabels.of(queue, queue.getClass().getSimpleName());
            state = overtaken.computeIfAbsent(new IdentityKey(queue), k -> new Overtaken(label));
        }
        state.count.incrementAndGet();
        state.threadNames.add(Thread.currentThread().getName());
        state.operations.add((peek ? "peek-then-" : "isEmpty-then-") + act);
    }

    /**
     * Consumes the thread's pending check on {@code queue}: a {@code poll} or {@code take} after a
     * check is the safe form, and an act after it relies on that take, not on the check.
     *
     * @param queue the queue the thread took from
     * @since 1.14.3
     */
    @SuppressWarnings("ReferenceEquality") // one queue, by identity
    public void agentPolled(Queue<?> queue) {
        if (!enabled || queue == null) {
            return;
        }
        HeadCheck check = headChecks.get();
        if (check.queue == queue) { // NOPMD CompareObjectsWithEquals - one queue, by identity
            check.clear();
        }
    }

    /**
     * Analyze BlockingQueue usage for issues.
     * 
     * @return a report of detected issues
     */
    public BlockingQueueReport analyze() {
        BlockingQueueReport report = new BlockingQueueReport();
        report.enabled = enabled;

        for (QueueState state : states()) {
            // A failed offer() is recorded because the caller read the return value and told us
            // so, which is exactly what correct backpressure looks like:
            //     if (!q.offer(x)) { retryLater(x); }
            // The old text called this "items silently dropped", asserting the caller ignored
            // the very value they must have inspected to report it. Counted and shown, not
            // treated as a finding — see hasIssues().
            if (state.offerFailureCount.get() > 0) {
                report.silentFailures.add(String.format(
                    "%s: offer() returned false %d times (queue full; check the caller handles "
                        + "the rejected item)",
                    state.name, state.offerFailureCount.get()));
            }

            // A rejected offer whose boolean the caller never read is the other thing entirely:
            // the element is gone and nothing in the program knows. This is the defect the count
            // above only hinted at, and the one rejected offer that is a finding (#454).
            if (state.discardedRejectionCount.get() > 0) {
                String dropped = String.format(
                    "%s: offer() returned false %d times and the caller discarded the result "
                        + "(those elements were dropped and nothing in the program knows)",
                    state.name, state.discardedRejectionCount.get());
                report.droppedElements.add(dropped);
                SiteCapture.Site droppedAt = state.droppedAt;
                if (droppedAt != null) {
                    report.droppedAt.putIfAbsent(dropped, droppedAt);
                }
            }

            // Likewise a null poll(): the canonical correct drain loop
            //     while ((x = q.poll()) != null) { ... }
            // ends with exactly one null per drain. Calling that "signal loss" flagged the
            // textbook implementation.
            if (state.pollFailureCount.get() > 0) {
                report.emptyPolls.add(String.format(
                    "%s: poll() returned null %d times (queue empty; normal for a drain loop)",
                    state.name, state.pollFailureCount.get()));
            }

            // Check for queue saturation (high water mark near capacity). A queue with no bound
            // has nothing to be near, which is what UNBOUNDED means here.
            int capacity = state.capacity.get();
            if (capacity > 0 && state.maxObservedSize.get() >= capacity * 0.9) {
                report.saturation.add(String.format(
                    "%s: queue reached %d/%d capacity (saturation risk)",
                    state.name, state.maxObservedSize.get(), capacity));
            }

            // Check for producer/consumer imbalance
            int totalProduces = state.offerCount.get() + state.putCount.get();
            int totalConsumes = state.pollCount.get() + state.takeCount.get();
            if (totalProduces > 0 && totalConsumes > 0) {
                double ratio = (double) totalProduces / totalConsumes;
                if (ratio > 2.0) {
                    report.producerConsumerImbalance.add(String.format(Locale.ROOT,
                        "%s: producer/consumer ratio %.1f (producers outpacing consumers)",
                        state.name, ratio));
                } else if (ratio < 0.5) {
                    report.producerConsumerImbalance.add(String.format(Locale.ROOT,
                        "%s: producer/consumer ratio %.1f (consumers outpacing producers)",
                        state.name, ratio));
                }
            }

            // Track queue activity
            report.queueActivity.put(state.name, String.format(
                "offers: %d (success: %d, failed: %d, failed and discarded: %d), polls: %d (success: %d, empty: %d), puts: %d, takes: %d, max size: %d",
                state.offerCount.get(), state.offerSuccessCount.get(), state.offerFailureCount.get(),
                state.discardedRejectionCount.get(),
                state.pollCount.get(), state.pollSuccessCount.get(), state.pollFailureCount.get(),
                state.putCount.get(), state.takeCount.get(), state.maxObservedSize.get()));
        }

        for (Overtaken state : overtaken.values()) {
            report.overtakenChecks.add(String.format(Locale.ROOT,
                    "%s: %s overtaken %d time(s) by another thread's take between the check and "
                            + "the act (threads: %s); the act throws NoSuchElementException on the "
                            + "last element or takes one the check never saw. Take with poll() and "
                            + "test the result for null instead",
                    state.label, String.join(", ", new TreeSet<>(state.operations)),
                    state.count.get(), String.join(", ", new TreeSet<>(state.threadNames))));
        }

        if (report.hasIssues()) {
            // HIGH, as grades() states it for the failOn gate, whatever a name in the text spells (#1583).
            IssueSeverity severity = IssueSeverity.HIGH;
            for (String finding : report.saturation) {
                report.structuredViolations.add(new Violation("BlockingQueue", severity,
                        finding, List.of(), Map.of(), Instant.now()));
            }
            for (String finding : report.droppedElements) {
                SiteCapture.Site droppedAt = report.droppedAt.get(finding);
                report.structuredViolations.add(new Violation("BlockingQueue", severity,
                        finding, droppedAt == null ? List.of() : List.of(droppedAt), Map.of(), Instant.now()));
            }
            for (String finding : report.overtakenChecks) {
                report.structuredViolations.add(new Violation("BlockingQueue", IssueSeverity.HIGH,
                        finding, List.of(), Map.of(), Instant.now()));
            }
        }
        return DetectorFailurePolicy.checkedReport(this, report);
    }

    /**
     * Report class for BlockingQueue analysis.
     */
    public static class BlockingQueueReport implements GradedFindings {
        private boolean enabled = true;
        final List<String> droppedElements = new ArrayList<>();
        /** Where the first dropped element of each dropped-element finding was offered (#1727). */
        final Map<String, SiteCapture.Site> droppedAt = new HashMap<>();
        final List<String> silentFailures = new ArrayList<>();
        final List<String> emptyPolls = new ArrayList<>();
        final List<String> saturation = new ArrayList<>();
        /** A check then a remove or element another thread's take overtook (#1249). */
        final List<String> overtakenChecks = new ArrayList<>();
        /** The findings as Violations, at the severity this detector states. */
        public final List<Violation> structuredViolations = new ArrayList<>();
        final List<String> producerConsumerImbalance = new ArrayList<>();
        final Map<String, String> queueActivity = new ConcurrentHashMap<>();

        /**
         * Check if any issues were detected.
         *
         * <p>Only saturation counts. A rejected {@code offer()}, a null {@code poll()} and a
         * lopsided producer/consumer ratio are all normal in correct code — the first two are
         * what the API returns when a bounded queue is doing its job, and the third is what any
         * bursty workload looks like. Gating on them meant a correct bounded-queue implementation
         * printed "BLOCKING QUEUE ISSUES DETECTED" in the consumer's CI, and with
         * {@code failOn = HIGH} it would fail their build. They remain in the report as counts,
         * which is where activity belongs; saturation is the one signal that says something is
         * actually wrong with the sizing.
         *
         * <p>The counts are not dead output. Both paths that surface this detector render the
         * report only when this method returns {@code true}, and then render all of it, so the
         * three arrive as context beneath a saturation finding and never on their own.
         * {@code BlockingQueueReportReachabilityTest} pins both halves.
         *
         * <p>The one rejected offer that does gate is the one whose boolean the caller never read.
         * "The caller discarded the result" is the real defect behind a rejected {@code offer},
         * and {@code recordOffer} is told only what the call returned, not whether anyone looked.
         * The bytecode does distinguish them - a discarded result compiles to a {@code POP} after
         * the invocation, where a checked one compiles to {@code IFNE}, {@code ISTORE} or
         * {@code IRETURN} - and the weaver answers it with one instruction of lookahead, calling
         * {@link BlockingQueueDetector#recordOfferResultDiscarded} in place of that {@code POP}
         * (#454). A dropped element is a finding on its own, saturation or not.
         *
         * @return {@code true} when this detector recorded something worth acting on
         */
        public boolean hasIssues() {
            return !saturation.isEmpty() || !droppedElements.isEmpty() || !overtakenChecks.isEmpty();
        }

        /**
         * One grade per finding, set by the path that produced it (#754).
         *
         * <p>A dropped element is an offer that returned {@code false} with its result discarded,
         * as the agent's woven call site or the test recorded it. That is true as recorded, and a
         * lossy queue may drop by design, so it is a {@link TrustTier#FACT} on
         * {@link DetectorTrust.Evidence#ASSERTED} evidence rather than a verdict. Saturation is 90%
         * of capacity, a threshold, and a full bounded queue is backpressure working, so it stays a
         * {@link TrustTier#PROMPT}; before this the whole detector was rated by it. The activity
         * counts are context, not findings, and are not graded. Every grade is
         * {@code HIGH}, as the structured findings are (#1583).
         */
        @Override
        public List<GradedFindings.Grade> grades() {
            if (!hasIssues()) {
                return List.of();
            }
            IssueSeverity severity = IssueSeverity.HIGH;
            List<GradedFindings.Grade> out = new ArrayList<>();
            for (String dropped : droppedElements) {
                out.add(new GradedFindings.Grade(severity, TrustTier.FACT, dropped, DetectorTrust.Evidence.ASSERTED));
            }
            for (String full : saturation) {
                out.add(new GradedFindings.Grade(severity, TrustTier.PROMPT, full, DetectorTrust.Evidence.HEURISTIC));
            }
            for (String check : overtakenChecks) {
                out.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, check,
                        DetectorTrust.Evidence.HEURISTIC));
            }
            return List.copyOf(out);
        }

        @Override
        public String toString() {
            if (!enabled) {
                return "BlockingQueueReport: disabled";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("BLOCKING QUEUE ISSUES DETECTED:\n");

            if (!droppedElements.isEmpty()) {
                sb.append("  Dropped Elements (offer returned false, result discarded):\n");
                for (String issue : droppedElements) {
                    sb.append("    - ").append(issue).append("\n");
                    SiteCapture.Site site = droppedAt.get(issue);
                    if (site != null) {
                        sb.append("      ").append(SiteCapture.REPORT_LINE).append("dropped ")
                                .append(site.render()).append('\n');
                    }
                }
            }

            if (!silentFailures.isEmpty()) {
                sb.append("  Silent Failures (offer returned false):\n");
                for (String issue : silentFailures) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!emptyPolls.isEmpty()) {
                sb.append("  Empty Polls (poll returned null):\n");
                for (String issue : emptyPolls) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!overtakenChecks.isEmpty()) {
                sb.append("  Check-Then-Act (another thread took between the check and the act):\n");
                for (String issue : overtakenChecks) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!saturation.isEmpty()) {
                sb.append("  Queue Saturation:\n");
                for (String issue : saturation) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!producerConsumerImbalance.isEmpty()) {
                sb.append("  Producer/Consumer Imbalance:\n");
                for (String issue : producerConsumerImbalance) {
                    sb.append("    - ").append(issue).append("\n");
                }
            }

            if (!queueActivity.isEmpty()) {
                sb.append("  Queue Activity:\n");
                for (Map.Entry<String, String> entry : queueActivity.entrySet()) {
                    sb.append("    - ").append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
                }
            }

            if (!hasIssues()) {
                sb.append("  No issues detected.\n");
            }

            sb.append("""
  Why: offer() returns false when a bounded queue is full. That is the API working, not a defect, as long as the caller reads the false and the rejected item goes somewhere. A false the caller discarded is the defect: that element is gone and nothing in the program knows.
       An empty poll() returning null instead of blocking causes downstream logic to proceed with missing data, producing wrong results.
       Queue saturation stalls producers and can cascade into a deadlock if producers are also consumers.
  Fix: always check offer() return value; use put() to block on full queues; use take() or poll(timeout) instead of poll()\
""");
            return sb.toString();
        }
    }
}
