package se.deversity.asynctest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.Collectors;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import se.deversity.vibetags.annotations.AIThreadSafe;

/**
 * Counts what the workers of an {@code @AsyncTest} run did, and asserts on the totals once the run
 * is over: that a gate ran exactly once, that a lock was won at most once, that every worker
 * handed out a different id, that every call's callback ran exactly once and none after its cancel, that a submitted
 * job ran at most once, that an observer is told state changes in an order they can happen in, that what each caller was told matches what a final read finds.
 *
 * <p>Hold one in a static field (or an instance field: the runner drives every round against one
 * test instance), record from the body, and assert in {@code @AfterAll} or {@code @AfterEach}:
 *
 * <pre>{@code
 * private static final RunOutcomes OUTCOMES = new RunOutcomes();
 *
 * @AsyncTest(threads = 8, invocations = 100)
 * void initialise() {
 *     if (service.initialiseIfNeeded()) OUTCOMES.record("initialised");
 *     OUTCOMES.recordValue(idGenerator.next());
 * }
 *
 * @AfterAll
 * static void check() {
 *     OUTCOMES.assertExactlyOnce("initialised");
 *     OUTCOMES.assertDistinct();
 * }
 * }</pre>
 *
 * <p>A failure names the event, the count and the first threads that recorded it. Totals are per
 * run, not per round. Recording costs one counter increment, plus one name for each of the first
 * few recordings of an event; nothing here is visible to the detectors.
 *
 * @since 1.13.0
 */
@AIThreadSafe(strategy = AIThreadSafe.Strategy.LOCK_FREE, note = "Counts are LongAdders and values"
        + " sit in a ConcurrentHashMap merge, each call's callbacks in its own"
        + " ConcurrentLinkedQueue, each subject's states in arrival order in one too, each cancel's time set once with putIfAbsent, each submitted id's counts in LongAdders and each effect's"
        + " acknowledgements in a ConcurrentLinkedQueue, so concurrent recorders never lose an update; the"
        + " assertions read totals after the run, when no worker is still recording.")
@API(status = Status.EXPERIMENTAL, since = "1.13.0")
public final class RunOutcomes {

    /** How many recorders of one event a failure message names. */
    private static final int THREADS_NAMED = 5;

    /** How many duplicated values a failure message lists. */
    private static final int DUPLICATES_LISTED = 10;

    private final ConcurrentMap<String, Event> events = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Integer> values = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Queue<String>> callbacks = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Queue<Object>> states = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Long> cancelledAt = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Queue<Late>> afterCancel = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Submissions> submissions = new ConcurrentHashMap<>();
    private final ConcurrentMap<Object, Queue<Ack>> acks = new ConcurrentHashMap<>();

    /** One event's count and the first threads that recorded it. */
    private static final class Event {
        final LongAdder count = new LongAdder();
        final AtomicInteger named = new AtomicInteger();
        final Queue<String> threads = new ConcurrentLinkedQueue<>();
    }

    /** A callback that ran {@code nanos} after the call that cancelled it had returned (#1971). */
    private record Late(String outcome, long nanos) { }

    /** One id's submissions, accepted and refused, and how often its work ran (#1939). */
    private static final class Submissions {
        final LongAdder accepted = new LongAdder();
        final LongAdder refused = new LongAdder();
        final LongAdder runs = new LongAdder();
    }

    /**
     * Records that {@code event} happened once, on the calling thread.
     *
     * @param event a name for what happened, such as {@code "initialised"}
     */
    public void record(String event) {
        Objects.requireNonNull(event, "event");
        Event e = events.computeIfAbsent(event, k -> new Event());
        e.count.increment();
        if (e.named.getAndIncrement() < THREADS_NAMED) {
            e.threads.add(Thread.currentThread().getName());
        }
    }

    /**
     * Records a value a worker produced, for {@link #assertDistinct()}.
     *
     * @param value the value, compared with {@code equals}
     */
    public void recordValue(Object value) {
        Objects.requireNonNull(value, "value");
        values.merge(value, 1, Integer::sum);
    }

    /**
     * {@return how many times {@code event} was recorded}
     *
     * @param event the event's name
     */
    public long count(String event) {
        Event e = events.get(Objects.requireNonNull(event, "event"));
        return e == null ? 0L : e.count.sum();
    }

    /**
     * Fails unless {@code event} was recorded exactly once.
     *
     * @param event the event's name
     * @throws AssertionError naming the count and the threads that recorded it
     */
    public void assertExactlyOnce(String event) {
        long count = count(event);
        if (count != 1) {
            throw new AssertionError(describe(event, count) + ", expected exactly 1" + recorders(event));
        }
    }

    /**
     * Fails if {@code event} was recorded more than once; never recording it passes.
     *
     * @param event the event's name
     * @throws AssertionError naming the count and the threads that recorded it
     */
    public void assertAtMostOnce(String event) {
        long count = count(event);
        if (count > 1) {
            throw new AssertionError(describe(event, count) + ", expected at most 1" + recorders(event));
        }
    }

    /**
     * Fails unless {@code event} was recorded exactly {@code expected} times.
     *
     * @param event    the event's name
     * @param expected the total the run should have produced
     * @throws AssertionError naming the count and the threads that recorded it
     */
    public void assertCount(String event, long expected) {
        long count = count(event);
        if (count != expected) {
            throw new AssertionError(describe(event, count) + ", expected " + expected + recorders(event));
        }
    }

    /**
     * Fails if any value passed to {@link #recordValue(Object)} was recorded more than once.
     *
     * @throws AssertionError listing the duplicated values and how often each was recorded
     */
    public void assertDistinct() {
        Map<String, Integer> duplicates = new TreeMap<>();
        values.forEach((value, times) -> {
            if (times > 1) {
                duplicates.put(String.valueOf(value), times);
            }
        });
        if (!duplicates.isEmpty()) {
            StringBuilder message = new StringBuilder()
                    .append(duplicates.size()).append(" of ").append(values.size())
                    .append(" recorded values were recorded more than once: ");
            int listed = 0;
            for (Map.Entry<String, Integer> d : duplicates.entrySet()) {
                if (listed == DUPLICATES_LISTED) {
                    message.append(", ...");
                    break;
                }
                message.append(listed > 0 ? ", " : "").append(d.getKey())
                        .append(" (").append(d.getValue()).append(" times)");
                listed++;
            }
            throw new AssertionError(message.toString());
        }
    }

    /**
     * Announces a call whose callback must run exactly once, such as a request sent with a
     * completion listener, so {@link #assertCalledBackOnce()} can name it if it is never answered
     * (#1967). Announcing the same call again changes nothing.
     *
     * @param call the call, compared with {@code equals}: the request, or its id
     * @since 1.15.2
     */
    public void expectCallback(Object call) {
        callbacks.computeIfAbsent(Objects.requireNonNull(call, "call"), k -> new ConcurrentLinkedQueue<>());
    }

    /**
     * Records that {@code call}'s callback ran, with what it was told, such as {@code "response"}
     * or {@code "timeout"}. A call nobody announced with {@link #expectCallback} counts from here on.
     *
     * @param call    the call, compared with {@code equals}
     * @param outcome what the callback was told, named in a failure
     * @since 1.15.2
     */
    public void recordCallback(Object call, String outcome) {
        Objects.requireNonNull(outcome, "outcome");
        Long cancelled = cancelledAt.get(Objects.requireNonNull(call, "call"));
        if (cancelled != null) {
            afterCancel.computeIfAbsent(call, k -> new ConcurrentLinkedQueue<>())
                    .add(new Late(outcome, System.nanoTime() - cancelled));
        }
        callbacks.computeIfAbsent(call, k -> new ConcurrentLinkedQueue<>()).add(outcome);
    }

    /**
     * Records that an observer of {@code subject} was told it is now in {@code state}: a circuit
     * breaker's {@code onStateChange}, a connection listener, a leader election callback. Call it as
     * the observer's first statement, so the recorded order is the order of arrival.
     *
     * @param subject what changed state, compared with {@code equals}: the breaker, or its name. One
     *                made anew each round needs a key of its own, the instance or its name and the
     *                round: under one name, a round's first change is judged as following the last
     *                round's last
     * @param state   the state the observer was told
     * @since 1.17.0
     */
    public void recordState(Object subject, Object state) {
        Objects.requireNonNull(state, "state");
        states.computeIfAbsent(Objects.requireNonNull(subject, "subject"), k -> new ConcurrentLinkedQueue<>())
                .add(state);
    }

    /**
     * Fails if the states recorded for a subject could not follow each other (#2023). A library
     * that changes its state with a compare-and-set and then tells the observer on whichever thread
     * won can tell it two changes in the reverse order, {@code OPEN} twice in a row for a breaker,
     * and the observer then acts on, or ends on, a state that is long gone.
     *
     * <p>Not every library promises an order: read what its documentation says before calling a
     * failure a defect.
     *
     * @param initial the state every subject is in before its first change
     * @param legal   the states that may follow each state; one with no entry may be followed by none
     * @throws AssertionError listing, for each subject told an impossible order, the first such
     *                        change and how many there were; or when no state was recorded, since
     *                        nothing was checked then
     * @since 1.17.0
     */
    public void assertStateOrder(Object initial, Map<?, ? extends Collection<?>> legal) {
        Objects.requireNonNull(initial, "initial");
        if (states.isEmpty()) {
            throw new AssertionError("no state was recorded, so nothing was checked:"
                    + " call recordState from the observer");
        }
        List<String> impossible = new ArrayList<>();
        states.forEach((subject, told) -> {
            Object before = initial;
            int arrivals = 0;
            int wrong = 0;
            String first = "";
            for (Object state : told) {
                arrivals++;
                Collection<?> next = legal.get(before);
                if (next == null || !next.contains(state)) {
                    wrong++;
                    if (wrong == 1) {
                        first = state + " after " + before + " as change " + arrivals;
                    }
                }
                before = state;
            }
            if (wrong > 0) {
                impossible.add(subject + " (told " + first + ", " + wrong + " of " + arrivals + " impossible)");
            }
        });
        if (!impossible.isEmpty()) {
            Collections.sort(impossible);
            throw new AssertionError(impossible.size() + " of " + states.size()
                    + " subjects were told state changes in an order they cannot take: "
                    + listed(impossible));
        }
    }

    /**
     * Fails if the last state recorded for {@code subject} is not the one it is in (#2023): an
     * observer told the last two changes in the reverse order keeps the wrong one for good. Call
     * it once the subject is quiet and its last notification has had time to arrive, and only for a
     * subject that changed state: one that never did has told its observer nothing, which fails here.
     *
     * @param subject what changed state, as given to {@link #recordState}
     * @param actual  the state the subject itself reports now
     * @throws AssertionError when the observer was last told another state, or none
     * @since 1.17.0
     */
    public void assertLastState(Object subject, Object actual) {
        Objects.requireNonNull(actual, "actual");
        Object last = null;
        for (Object state : states.getOrDefault(subject, new ConcurrentLinkedQueue<>())) {
            last = state;
        }
        if (!actual.equals(last)) {
            throw new AssertionError(subject + " is " + actual + ", but its observer was "
                    + (last == null ? "never told any state" : "last told " + last));
        }
    }

    /**
     * Records that the call that cancels {@code call} has returned: a future's {@code cancel}, a
     * subscription's {@code close}, a listener's removal. Call it right after that call. A callback
     * {@link #recordCallback} records from here on is late, for
     * {@link #assertNotCalledBackAfterCancel}. Only the first cancel of a call counts.
     *
     * @param call the call, compared with {@code equals}, as given to {@link #recordCallback}
     * @since 1.17.0
     */
    public void recordCancelled(Object call) {
        cancelledAt.putIfAbsent(Objects.requireNonNull(call, "call"), System.nanoTime());
    }

    /**
     * Fails if a callback ran more than {@code grace} after the call that cancelled it had returned
     * (#1971): a retry left armed, a timer never stopped.
     *
     * <p>A callback already on its way when the cancel returned is allowed by most libraries, and
     * it may record a moment later, so {@code grace} says how long after the cancel one is still
     * that. Pick it well under the retry or timer delay that would show the defect, and
     * {@link Duration#ZERO} only for a library that promises none after the cancel returns. Keep
     * the run going long enough for a late callback to come before asserting. A cancel and a
     * callback recorded under keys that are not equal, a future and its request's id, never meet,
     * so see the check fail once on a call you do not cancel properly.
     *
     * @param grace how long after the cancel returned a callback may still record
     * @throws AssertionError listing the calls called back too late, with what each callback was
     *                        told and how long after the cancel; or when no call was recorded as
     *                        cancelled, since nothing was checked then
     * @since 1.17.0
     */
    public void assertNotCalledBackAfterCancel(Duration grace) {
        long allowed = grace.toNanos();
        if (allowed < 0) {
            throw new IllegalArgumentException("grace must not be negative: " + grace);
        }
        if (cancelledAt.isEmpty()) {
            throw new AssertionError("no call was recorded as cancelled, so nothing was checked:"
                    + " call recordCancelled when the cancel has returned");
        }
        Map<String, String> late = new TreeMap<>();
        afterCancel.forEach((call, answers) -> {
            String told = answers.stream().filter(a -> allowed == 0 || a.nanos() > allowed)
                    .map(a -> a.outcome() + " after " + TimeUnit.NANOSECONDS.toMillis(a.nanos()) + " ms")
                    .collect(Collectors.joining(", "));
            if (!told.isEmpty()) {
                late.put(String.valueOf(call), told);
            }
        });
        if (!late.isEmpty()) {
            throw new AssertionError(late.size() + " of " + cancelledAt.size()
                    + " cancelled calls were called back after the cancel had returned: "
                    + listed(late.entrySet().stream().map(c -> c.getKey() + " (" + c.getValue() + ")").toList()));
        }
    }

    /**
     * Fails if a call's callback ran more than once, such as a response and a timeout for one
     * request (#1970), or if an announced call was never called back (#1967).
     *
     * @throws AssertionError listing the calls answered more than once, with what each callback was
     *                        told in the order recorded, and the calls never answered
     * @since 1.15.2
     */
    public void assertCalledBackOnce() {
        Map<String, String> repeated = new TreeMap<>();
        List<String> unanswered = new ArrayList<>();
        callbacks.forEach((call, answers) -> {
            if (answers.isEmpty()) {
                unanswered.add(String.valueOf(call));
            } else if (answers.size() > 1) {
                repeated.put(String.valueOf(call), String.join(", ", answers));
            }
        });
        if (repeated.isEmpty() && unanswered.isEmpty()) {
            return;
        }
        Collections.sort(unanswered);
        List<String> parts = new ArrayList<>();
        if (!repeated.isEmpty()) {
            parts.add(repeated.size() + " of " + callbacks.size() + " calls were called back more than once: "
                    + listed(repeated.entrySet().stream().map(c -> c.getKey() + " (" + c.getValue() + ")").toList()));
        }
        if (!unanswered.isEmpty()) {
            parts.add(unanswered.size() + " of " + callbacks.size() + " calls were never called back: "
                    + listed(unanswered));
        }
        throw new AssertionError(String.join("; ", parts));
    }

    /**
     * Records one submission of a job, listener call or event, and whether the caller was told it
     * was accepted (#1939). Record it on the thread that submitted, with what the submit call
     * returned; a submit refused by an exception is a refusal.
     *
     * <p>Record only the submissions that compete for one run. A first attempt that failed and is
     * meant to be retried is not one of them.
     *
     * @param id       what must run at most once, compared with {@code equals}: a job instance, an
     *                 event, a publication
     * @param accepted whether the caller was told the work would run
     * @since 1.15.2
     */
    public void recordSubmission(Object id, boolean accepted) {
        Submissions s = submissions.computeIfAbsent(Objects.requireNonNull(id, "id"), k -> new Submissions());
        (accepted ? s.accepted : s.refused).increment();
    }

    /**
     * Records that the work submitted under {@code id} ran, from whichever thread runs it: the job's
     * step, the listener, the event handler (#1939).
     *
     * @param id the id its submissions were recorded under
     * @since 1.15.2
     */
    public void recordRun(Object id) {
        submissions.computeIfAbsent(Objects.requireNonNull(id, "id"), k -> new Submissions()).runs.increment();
    }

    /**
     * Fails unless every id passed to {@link #recordSubmission} or {@link #recordRun} ran at most
     * once, ran once when a submission of it was accepted, and did not run when every submission of
     * it was refused (#1939). Two callers both told "accepted" for one run pass: an idempotent
     * submit may answer that way.
     *
     * <p>The counts are read when this is called, so call it once every run has finished: after the
     * run, or from the body after a rendezvous that waits for the round's work.
     *
     * @throws AssertionError listing the ids that ran more than once, those accepted and never run,
     *                        and those that ran although every submission was refused
     * @since 1.15.2
     */
    public void assertRunAtMostOnce() {
        Map<String, String> twice = new TreeMap<>();
        List<String> neverRan = new ArrayList<>();
        List<String> ranRefused = new ArrayList<>();
        submissions.forEach((id, s) -> {
            long runs = s.runs.sum();
            long accepted = s.accepted.sum();
            long submitted = accepted + s.refused.sum();
            if (runs > 1) {
                twice.put(String.valueOf(id), "ran " + runs + " times, " + accepted + " of " + submitted
                        + " submissions accepted");
            } else if (runs == 0 && accepted > 0) {
                neverRan.add(String.valueOf(id));
            } else if (runs == 1 && submitted > 0 && accepted == 0) {
                ranRefused.add(String.valueOf(id));
            }
        });
        if (twice.isEmpty() && neverRan.isEmpty() && ranRefused.isEmpty()) {
            return;
        }
        int ids = submissions.size();
        List<String> parts = new ArrayList<>();
        if (!twice.isEmpty()) {
            parts.add(twice.size() + " of " + ids + " ids ran more than once: "
                    + listed(twice.entrySet().stream().map(t -> t.getKey() + " (" + t.getValue() + ")").toList()));
        }
        if (!neverRan.isEmpty()) {
            Collections.sort(neverRan);
            parts.add(neverRan.size() + " of " + ids + " ids were accepted and never ran: " + listed(neverRan));
        }
        if (!ranRefused.isEmpty()) {
            Collections.sort(ranRefused);
            parts.add(ranRefused.size() + " of " + ids + " ids ran although every submission was refused: "
                    + listed(ranRefused));
        }
        throw new AssertionError(String.join("; ", parts));
    }

    /**
     * What a caller was told about one operation, for {@link #recordAck}: the contract that what
     * the caller was told matches what happened (#1938).
     *
     * @since 1.15.2
     */
    public enum Ack {
        /** Told the operation succeeded: its effect must be in the final state, exactly once. */
        ACKED,
        /** Told the operation failed or was rolled back: its effect must not be in the final state. */
        FAILED,
        /** Told nothing definite, such as a timeout: its effect may be there once, or not at all. */
        UNKNOWN
    }

    /**
     * Records what a caller was told about one operation whose effect a final read can find: a row,
     * a message, a log entry (#1938). Record it where the call returned or threw. A retry of the
     * same effect records again under the same name; the effect is then held to the strongest
     * answer, {@code ACKED} over {@code UNKNOWN} over {@code FAILED}.
     *
     * @param effect what the operation leaves behind, compared with {@code equals} against what
     *               {@link #assertAcknowledgedApplied} is given
     * @param ack    what the caller was told
     * @since 1.15.2
     */
    public void recordAck(Object effect, Ack ack) {
        Objects.requireNonNull(ack, "ack");
        acks.computeIfAbsent(Objects.requireNonNull(effect, "effect"), k -> new ConcurrentLinkedQueue<>()).add(ack);
    }

    /**
     * Fails unless {@code found}, the effects a final read of the object under test returned,
     * matches what every caller was told (#1938): each {@link Ack#ACKED} effect is in it exactly
     * once, no effect told only {@link Ack#FAILED} is in it, and an {@link Ack#UNKNOWN} one is in it
     * at most once. An effect in {@code found} that nobody recorded, such as seeded data, is not
     * judged.
     *
     * <p>Read the final state once every operation has returned: after the run, or from the body
     * after a rendezvous. To check each round against a store of its own, keep one
     * {@code RunOutcomes} per round.
     *
     * @param found every effect the final read found, one element per occurrence
     * @throws AssertionError listing the acknowledged effects that are missing, the failed effects
     *                        that are present, and every recorded effect present more than once,
     *                        each with what its callers were told
     * @since 1.15.2
     */
    public void assertAcknowledgedApplied(Collection<?> found) {
        Map<Object, Integer> occurrences = new HashMap<>();
        for (Object effect : Objects.requireNonNull(found, "found")) {
            occurrences.merge(effect, 1, Integer::sum);
        }
        Map<String, String> repeated = new TreeMap<>();
        List<String> missing = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        int acked = 0;
        int failed = 0;
        for (Map.Entry<Object, Queue<Ack>> e : acks.entrySet()) {
            List<Ack> told = List.copyOf(e.getValue());
            int times = occurrences.getOrDefault(e.getKey(), 0);
            boolean ack = told.contains(Ack.ACKED);
            boolean onlyFailed = !ack && !told.contains(Ack.UNKNOWN);
            acked += ack ? 1 : 0;
            failed += onlyFailed ? 1 : 0;
            if (times > 1) {
                repeated.put(String.valueOf(e.getKey()), told.stream().map(Ack::name)
                        .collect(Collectors.joining(", ")) + "; found " + times + " times");
            } else if (ack && times == 0) {
                missing.add(String.valueOf(e.getKey()));
            } else if (onlyFailed && times == 1) {
                kept.add(String.valueOf(e.getKey()));
            }
        }
        List<String> parts = new ArrayList<>();
        if (!missing.isEmpty()) {
            Collections.sort(missing);
            parts.add(missing.size() + " of " + acked + " acknowledged effects are missing: " + listed(missing));
        }
        if (!kept.isEmpty()) {
            Collections.sort(kept);
            parts.add(kept.size() + " of " + failed + " failed effects are present: " + listed(kept));
        }
        if (!repeated.isEmpty()) {
            parts.add(repeated.size() + " effects are present more than once: "
                    + listed(repeated.entrySet().stream().map(r -> r.getKey() + " (" + r.getValue() + ")").toList()));
        }
        if (!parts.isEmpty()) {
            throw new AssertionError(String.join("; ", parts));
        }
    }

    /** {@return the first {@value #DUPLICATES_LISTED} of {@code items}, comma-separated} */
    private static String listed(List<String> items) {
        String shown = String.join(", ", items.subList(0, Math.min(items.size(), DUPLICATES_LISTED)));
        return items.size() > DUPLICATES_LISTED ? shown + ", ..." : shown;
    }

    private static String describe(String event, long count) {
        return "'" + event + "' happened " + count + (count == 1 ? " time" : " times");
    }

    private String recorders(String event) {
        Event e = events.get(event);
        return e == null || e.threads.isEmpty() ? "" : "; first recorded by " + String.join(", ", e.threads);
    }
}
