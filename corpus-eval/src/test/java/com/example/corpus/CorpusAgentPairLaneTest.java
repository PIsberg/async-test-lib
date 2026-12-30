package com.example.corpus;

import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.type.TypeFactory;
import com.fasterxml.jackson.databind.util.StdDateFormat;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.AbstractExecutionThreadService;
import com.google.common.util.concurrent.Monitor;
import com.google.common.util.concurrent.Uninterruptibles;
import com.zaxxer.hikari.util.UtilityElf;
import jakarta.persistence.EntityManager;
import org.slf4j.MDC;
import io.netty.util.internal.shaded.org.jctools.queues.MessagePassingQueue;
import io.netty.util.internal.shaded.org.jctools.queues.MpscArrayQueue;
import org.apache.mina.filter.codec.ProtocolCodecSession;
import org.apache.mina.filter.codec.ProtocolEncoderOutput;
import org.apache.mina.filter.codec.textline.TextLineEncoder;
import org.jgroups.JChannel;
import org.jgroups.ObjectMessage;
import org.jgroups.protocols.SHARED_LOOPBACK;
import org.jgroups.protocols.SHARED_LOOPBACK_PING;
import org.jgroups.protocols.UNICAST3;
import org.jgroups.protocols.pbcast.GMS;
import org.jgroups.protocols.pbcast.NAKACK2;
import org.jgroups.protocols.pbcast.STABLE;
import org.jgroups.stack.Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import se.deversity.asynctest.AsyncTest;

import java.io.IOException;
import java.io.UncheckedIOException;

import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.List;
import java.util.ArrayList;
import java.util.Date;
import java.util.Formatter;
import java.util.HashMap;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The agent-pair lane: JDK types, with test bodies that record nothing at all.
 *
 * <p><strong>Why it exists.</strong> The recording lane reaches a detector by calling the
 * {@code record*} API on its behalf. Eighteen detectors have no such call to make: their input is
 * a JDK call site the agent rewrites, and nothing in {@code AsyncTestContext} stands in for it.
 * They were therefore unpaired in every lane - present in the roster, exercised by nothing, with
 * "no false positive from detector X" and "X never ran" the same row all over again, which is the
 * exact failure the recording lane was built to end.
 *
 * <p><strong>How a pair works here.</strong> There is no instrumentation to write, so the two
 * halves are the bug and its fix, written the way they are written in real code. The MUST_FIRE
 * row puts one instance in a static field and lets every thread call it; the MUST_STAY_SILENT row
 * gives each thread its own. Everything else is the same: the same methods, on the same types,
 * through the same substituted call sites. What separates the rows is which object is on the
 * receiver end, which is precisely the question these detectors claim to answer.
 *
 * <p><strong>What holds it honest.</strong> {@link AgentRowPremise} fails the lane if any body
 * touches the recording API, because a row that fed its own detector would pass while measuring
 * nothing. {@link CorpusGates#checkPairLane} requires the agent to be attached with
 * {@code -javaagent} here, for the same reason the recording lane requires it to be absent: with
 * only one feed live, a finding has exactly one possible source.
 *
 * <p><strong>Why the bodies swallow exceptions.</strong> Sharing these instances is not merely
 * unsound, it throws - {@code SimpleDateFormat.format} from inside its own {@code Calendar},
 * {@code StringBuilder.append} from the array copy, {@code Matcher.group} with no match in
 * progress. That is the bug doing what the bug does, and it happens after the substituted call
 * site has already reported. Letting it out would fail the run for succeeding.
 */
@ExtendWith({SubjectTracking.class, LibraryRowsOnly.class})
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CorpusAgentPairLaneTest {

    static final int THREADS = 6;
    static final int INVOCATIONS = 40;

    /** The pattern every matcher row compiles against; Pattern itself is thread-safe. */
    private static final Pattern PATTERN = Pattern.compile("([a-z]+)-([0-9]+)");

    /** The input both matcher rows match, so the two differ only in the Matcher's scope. */
    private static final String MATCH_INPUT = "corpus-42";

    /** The bytes both digest rows feed, so the two differ only in the digest's scope. */
    private static final byte[] PAYLOAD = "corpus".getBytes(StandardCharsets.UTF_8);

    // --- The shared halves. One instance each, reached by every thread of every round, which is
    //     what a cached formatter in a static field is.

    private static final SimpleDateFormat SHARED_DATE_FORMAT = new SimpleDateFormat("yyyy-MM-dd");

    private static final Matcher SHARED_MATCHER = PATTERN.matcher(MATCH_INPUT);

    /** The Matcher every thread hands to Groovy; its own instance, so the JDK row's counts stay apart. */
    private static final Matcher SHARED_GROOVY_MATCHER = PATTERN.matcher(MATCH_INPUT);

    private static MessageDigest sharedDigest;

    private static final Calendar SHARED_CALENDAR = Calendar.getInstance();

    private static final StringBuilder SHARED_BUILDER = new StringBuilder();

    private static final DecimalFormat SHARED_DECIMAL_FORMAT = new DecimalFormat("#,##0.00");

    private static final Formatter SHARED_FORMATTER = new Formatter(new StringBuilder());

    // --- The lock-order pair'"'"'s two locks. Static, because the detector pools its edges by lock
    //     identity across the whole run: a fresh pair per body execution would produce a fresh
    //     pair of node names and never close a cycle.

    private static final ReentrantLock LOCK_A = new ReentrantLock();

    private static final ReentrantLock LOCK_B = new ReentrantLock();

    /**
     * Serialises the lock-order rows, so that writing an inversion does not mean suffering one.
     *
     * <p>A one-permit Semaphore rather than a lock on purpose. A lock or a monitor around both
     * orders is a gate: the two nestings could never be in progress at once, the code cannot
     * deadlock, and LockOrderValidator rightly stays silent on it (#1242), which since #1243 holds
     * for a woven synchronized block too. A semaphore is not a lock to the validator, so the rows
     * still measure the order the locks were taken in.
     */
    /** The monitors the synchronized lock-order rows nest (#1243). */
    private static final Object MONITOR_ORDER_A = new Object();
    private static final Object MONITOR_ORDER_B = new Object();
    /** Written only while both MONITOR_ORDER monitors are held. */
    private static int monitorOrderWork;

    private static final Semaphore ORDER_GUARD = new Semaphore(1);

    /** Runs {@code body} holding {@link #ORDER_GUARD}. */
    private static void orderSerialised(Runnable body) {
        ORDER_GUARD.acquireUninterruptibly();
        try {
            body.run();
        } finally {
            ORDER_GUARD.release();
        }
    }

    // --- The confined halves. A ThreadLocal where building the instance is the expense that made
    //     someone cache it in the first place, and a plain local where it is not.

    private static final ThreadLocal<SimpleDateFormat> CONFINED_DATE_FORMAT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyy-MM-dd"));

    private static final ThreadLocal<MessageDigest> CONFINED_DIGEST =
            ThreadLocal.withInitial(CorpusAgentPairLaneTest::newDigest);

    private static final ThreadLocal<DecimalFormat> CONFINED_DECIMAL_FORMAT =
            ThreadLocal.withInitial(() -> new DecimalFormat("#,##0.00"));

    /** Generated per run: the rows measure who shares the Mac, not what it authenticates. */
    private static final javax.crypto.SecretKey HMAC_KEY = newHmacKey();

    private static final javax.crypto.Mac SHARED_MAC = newMac();

    private static final ThreadLocal<javax.crypto.Mac> CONFINED_MAC =
            ThreadLocal.withInitial(CorpusAgentPairLaneTest::newMac);

    @BeforeAll
    static void installRecorder() throws NoSuchAlgorithmException {
        CorpusRecorder.install();
        startTheChannel();
        sharedDigest = MessageDigest.getInstance("SHA-256");
        occupyTheMonitorFromAnotherThread();
    }

    @AfterAll
    static void reportAndGate() throws IOException {
        LANE_OVER.countDown();
        jgroupsChannel.close();
        SERVICE_LEFT_RUNNING.stopAsync();
        LEAKING_SERVICE.stopAsync();
        LEFT_RUNNING.forEach(ExecutorService::shutdownNow);
        GLOBAL_LAUNCHES.forEach(job -> job.cancel((java.util.concurrent.CancellationException) null));
        WAITING_SENDERS.forEach(job -> job.cancel((java.util.concurrent.CancellationException) null));
        System.clearProperty(PROPERTY);
        SHARED_POOL.shutdownNow();
        SHARED_SCHEDULER.shutdownNow();
        NATIVE_CALLS_OFF_THE_CARRIER.shutdownNow();
        CorpusRecorder.uninstall();
        SHARED_FORMATTER.close();
        SHARED_DEFLATER.end();
        CorpusLane lane = CorpusLane.current();
        Path report = CorpusReport.writeRecording(
                CorpusRecorder.findings(), THREADS, INVOCATIONS, lane);
        System.out.println("Corpus agent-pair-lane report written to " + report.toAbsolutePath());
        System.out.println(CorpusReport.recordingSummary(CorpusRecorder.findings(), lane));
        if (lane == CorpusLane.AGENT_PAIRS_LIBRARY_EXCLUDED) {
            // Only library rows ran, so the deadlock ordering premise and the full pair-lane gates
            // have nothing to check here; this lane asks one question and gates on it alone.
            CorpusGates.checkLibraryExclusionLane(CorpusRecorder.findings(),
                    CorpusAgentPairLaneTest.class, THREADS * INVOCATIONS);
            return;
        }
        theDeadlockRowsRanInOrder();
        CorpusGates.checkPairLane(
                CorpusRecorder.findings(), lane, CorpusAgentPairLaneTest.class);
    }

    // --- SimpleDateFormat --------------------------------------------------------------------

    /**
     * Every thread formats through the one instance in the static field.
     *
     * <p>{@code format} runs the date into the instance's own {@code Calendar} and then reads the
     * fields back out of it, so a second thread's write lands between the first thread's write and
     * its read. The output is silently wrong when it is not an exception.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_simpleDateFormat_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_DATE_FORMAT.format(new Date()));
    }

    /** The same call, on the per-thread instance the class javadoc tells you to use. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_simpleDateFormat_oneInstancePerThread() {
        swallowingTheRace(() -> CONFINED_DATE_FORMAT.get().format(new Date()));
    }

    // --- Matcher -----------------------------------------------------------------------------

    /**
     * Every thread drives the one Matcher in the static field.
     *
     * <p>A Matcher holds the region, the append position and the group bounds of the last match.
     * Two threads in one instance means {@code group} reads bounds another thread has already
     * replaced, or none at all.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_matcher_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            SHARED_MATCHER.reset();
            if (SHARED_MATCHER.find()) {
                SHARED_MATCHER.group(1);
            }
        });
    }

    /** A Matcher per call from the shared Pattern, which is how the API is meant to be used. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_matcher_oneInstancePerThread() {
        swallowingTheRace(() -> {
            Matcher mine = PATTERN.matcher(MATCH_INPUT);
            mine.reset();
            if (mine.find()) {
                mine.group(1);
            }
        });
    }

    // --- MessageDigest -----------------------------------------------------------------------

    /**
     * Every thread accumulates into the one digest.
     *
     * <p>{@code update} appends to the instance's buffer and {@code digest} drains and resets it,
     * so what comes out is a hash of an interleaving of every thread's input. Nothing throws and
     * nothing looks wrong; the value is just not the hash of anything anyone asked for.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_messageDigest_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            sharedDigest.update(PAYLOAD);
            sharedDigest.digest();
        });
    }

    /** The same two calls against a digest the thread owns, which is the documented pattern. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_messageDigest_oneInstancePerThread() {
        swallowingTheRace(() -> {
            MessageDigest mine = CONFINED_DIGEST.get();
            mine.update(PAYLOAD);
            mine.digest();
        });
    }

    // --- Mac (#1321) --------------------------------------------------------------------------

    /**
     * Every thread computes its tag on the one Mac.
     *
     * <p>{@code update} folds bytes into the instance's running state and {@code doFinal} finishes
     * and resets it, so the tag covers an interleaving of every thread's input, or the provider
     * throws from the middle of its own buffer.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mac_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            SHARED_MAC.update(PAYLOAD);
            SHARED_MAC.doFinal();
        });
    }

    /** The same two calls against a Mac the thread owns. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mac_oneInstancePerThread() {
        swallowingTheRace(() -> {
            javax.crypto.Mac mine = CONFINED_MAC.get();
            mine.update(PAYLOAD);
            mine.doFinal();
        });
    }

    // --- Calendar ----------------------------------------------------------------------------

    /**
     * Every thread reads and writes the one Calendar.
     *
     * <p>{@code get} computes the whole field set from the instance's time on the first call after
     * a change and caches it. A {@code set} from another thread invalidates that cache under a
     * read already in flight.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_calendar_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            SHARED_CALENDAR.set(Calendar.MILLISECOND, 0);
            SHARED_CALENDAR.get(Calendar.DAY_OF_YEAR);
        });
    }

    /** The same field traffic against a Calendar nothing else can see. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_calendar_oneInstancePerThread() {
        swallowingTheRace(() -> {
            Calendar mine = Calendar.getInstance();
            mine.set(Calendar.MILLISECOND, 0);
            mine.get(Calendar.DAY_OF_YEAR);
        });
    }

    // --- StringBuilder -----------------------------------------------------------------------

    /**
     * Every thread appends to the one builder.
     *
     * <p>{@code append} reads {@code count}, writes the backing array at that index and writes
     * {@code count} back, with no synchronization anywhere - that is the whole difference between
     * this class and {@code StringBuffer}. A shared one loses appends or throws out of the copy.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_stringBuilder_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_BUILDER.append("x"));
    }

    /** A builder local to the body, which is what the compiler emits for {@code "a" + b}. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_stringBuilder_oneInstancePerThread() {
        swallowingTheRace(() -> new StringBuilder().append("x").append("y"));
    }

    // --- DecimalFormat -----------------------------------------------------------------------

    /**
     * Every thread formats through the one DecimalFormat.
     *
     * <p>It formats through the mutable digit list it inherits from {@code NumberFormat}, whose
     * javadoc states that number formats are not synchronized, so two numbers interleave into one
     * buffer.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_decimalFormat_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_DECIMAL_FORMAT.format(1234.5));
    }

    /** The same call on the per-thread instance the javadoc's remedy produces. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_decimalFormat_oneInstancePerThread() {
        swallowingTheRace(() -> CONFINED_DECIMAL_FORMAT.get().format(1234.5));
    }

    // --- Formatter ---------------------------------------------------------------------------

    /**
     * Every thread formats into the one Formatter.
     *
     * <p>A Formatter writes through to the Appendable it was constructed over and keeps the last
     * {@code IOException} as instance state, so sharing one interleaves the output and the error
     * flag together.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_formatter_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_FORMATTER.format("%d;", 1));
    }

    /** A Formatter over a local builder, which is what {@code String.format} builds per call. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_formatter_oneInstancePerThread() {
        swallowingTheRace(() -> {
            try (Formatter mine = new Formatter(new StringBuilder())) {
                mine.format("%d;", 1);
            }
        });
    }

    /**
     * Sleeps one millisecond with this class's monitor held, which is the finding.
     */
    private static synchronized void sleepHoldingTheClassMonitor() throws InterruptedException {
        Thread.sleep(1);
    }

    /** The same millisecond with nothing held, which is not. */
    private static void sleepHoldingNothing() throws InterruptedException {
        Thread.sleep(1);
    }

    /** A small file the blocking I/O pair reads (#2185). */
    private static final Path SETTINGS_FILE = settingsFile();

    private static Path settingsFile() {
        try {
            Path file = java.nio.file.Files.createTempFile("corpus-settings", ".properties");
            java.nio.file.Files.writeString(file, "timeout=30\n");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String lastSettings = "";

    /** Reads the settings file with this class's monitor held, which is the finding. */
    private static synchronized void readSettingsHoldingTheClassMonitor() {
        try {
            lastSettings = java.nio.file.Files.readString(SETTINGS_FILE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The same read before the monitor is taken, only to publish what was read. */
    private static void readSettingsThenPublish() {
        String text;
        try {
            text = java.nio.file.Files.readString(SETTINGS_FILE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        synchronized (CorpusAgentPairLaneTest.class) {
            lastSettings = text;
        }
    }

    // --- Semaphore ---------------------------------------------------------------------------

    /**
     * Takes a permit and never gives it back.
     *
     * <p>One semaphore per body execution, so the leak cannot starve the other workers and hang
     * the round. The detector counts acquisitions against releases, and one unmatched acquire is
     * the whole precondition.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_semaphore_permitNeverReturned() {
        counted(() -> {
            Semaphore leaked = new Semaphore(1);
            leaked.acquire();
        });
    }

    /** The same two call sites with the release where it belongs. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_semaphore_permitReturnedInFinally() {
        counted(() -> {
            Semaphore balanced = new Semaphore(1);
            balanced.acquire();
            try {
                Thread.onSpinWait();
            } finally {
                balanced.release();
            }
        });
    }

    // --- CountDownLatch ----------------------------------------------------------------------

    /**
     * Waits on a latch nothing will ever count down, and drops the false.
     *
     * <p>The latch is local and its count is one, so no thread in the run can reach it. The timed
     * await must return false, which makes the finding a property of the code rather than of the
     * scheduler.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_countDownLatch_awaitTimedOut() {
        counted(() -> {
            CountDownLatch unreachable = new CountDownLatch(1);
            unreachable.await(1, TimeUnit.MILLISECONDS);
        });
    }

    /** The same timed await, on a latch this thread has already counted down. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_countDownLatch_awaitSawItsCount() {
        counted(() -> {
            CountDownLatch reached = new CountDownLatch(1);
            reached.countDown();
            reached.await(1, TimeUnit.SECONDS);
        });
    }

    // --- Latch misuse -------------------------------------------------------------------------

    /**
     * Counts a latch of two down three times, which is one count-down more than it was created for.
     *
     * <p>Nothing here says what the count is. {@code LatchMisuseDetector} has to read it off the
     * latch through the woven {@code countDown} call site, before the first count-down takes it
     * away, and this row fails if it reads more than two: three recorded count-downs against an
     * inferred count of three is not a finding, and a count of one is never reported (#1767).
     *
     * <p>The latch is created in the body, so the arithmetic is over this execution's calls
     * and nothing else.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_latchMisuse_countedDownPastItsCount() {
        counted(() -> {
            CountDownLatch overCounted = new CountDownLatch(2);
            overCounted.countDown();
            overCounted.countDown();
            overCounted.countDown();
            overCounted.await(1, TimeUnit.SECONDS);
        });
    }

    /** The same two call sites on the same latch, counted down as many times as it was made for. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_latchMisuse_countedDownExactly() {
        counted(() -> {
            CountDownLatch exact = new CountDownLatch(2);
            exact.countDown();
            exact.countDown();
            exact.await(1, TimeUnit.SECONDS);
        });
    }

    /** One signal sent from two places: the latch starts at one, so the second call does nothing (#1767). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_latchMisuse_oneSignalSentTwice() {
        counted(() -> {
            CountDownLatch done = new CountDownLatch(1);
            try {
                done.countDown();
            } finally {
                done.countDown();
            }
            done.await(1, TimeUnit.SECONDS);
        });
    }

    // --- Blocking queue -----------------------------------------------------------------------

    /**
     * Fills a queue of two before draining any of it, so its observed peak reaches its bound.
     *
     * <p>The bound is nowhere in this body either: {@code BlockingQueueDetector} has to take it
     * from the queue, as {@code remainingCapacity() + size()}, through the same woven call sites
     * that deliver the operations. The variable is typed as the interface because that is the
     * owner the weaver substitutes on - an {@code ArrayBlockingQueue}-typed call site is a
     * different method reference and would go unwoven.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingQueue_filledToCapacity() {
        counted(() -> {
            BlockingQueue<String> saturated = new ArrayBlockingQueue<>(2);
            saturated.put("first");
            saturated.offer("second");
            saturated.poll();
        });
    }

    /** The same three call sites on the same bound, with the poll moved in between. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingQueue_drainedAsItFilled() {
        counted(() -> {
            BlockingQueue<String> keepingUp = new ArrayBlockingQueue<>(2);
            keepingUp.put("first");
            keepingUp.poll();
            keepingUp.offer("second");
            keepingUp.poll();
        });
    }

    /**
     * Fills a queue of two, then offers a third as a statement and never looks at the answer.
     *
     * <p>The offer is rejected and its {@code false} is popped: that is the instruction the
     * weaver's lookahead reads, and the drop it reports is the finding (#454). Saturation fires
     * here too, at two of two, so this row alone would not distinguish the two; its twin does.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingQueue_rejectionDiscarded() {
        counted(() -> {
            BlockingQueue<String> full = new ArrayBlockingQueue<>(2);
            full.put("first");
            full.put("second");
            full.offer("third");
        });
    }

    /**
     * The same puts and the same offer-as-a-statement, with a poll after each put.
     *
     * <p>The offer is accepted, so the popped boolean is {@code true}, and the peak never leaves
     * one, so saturation cannot carry a finding either. This is the commonest shape offer takes
     * in production, and a lookahead that reported every popped result would fire on it.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingQueue_discardedOfferAccepted() {
        counted(() -> {
            BlockingQueue<String> roomy = new ArrayBlockingQueue<>(2);
            roomy.put("first");
            roomy.poll();
            roomy.put("second");
            roomy.poll();
            roomy.offer("third");
        });
    }

    // --- Thread.sleep ------------------------------------------------------------------------

    /**
     * Sleeps inside a synchronized method, so the monitor is held for the duration.
     *
     * <p>The sleep is one level down because the substitution keyed to it is conditional on the
     * enclosing method being synchronized: that is where the monitor it reports comes from. The
     * two rows therefore differ in the {@code synchronized} modifier on the helper and in nothing
     * else, and the same-calls gate has nothing to compare here - the MUST_FIRE half having to
     * fire is what carries this pair.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sleep_whileHoldingTheMonitor() {
        counted(CorpusAgentPairLaneTest::sleepHoldingTheClassMonitor);
    }

    /** The same one-millisecond sleep with no monitor held anywhere above it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sleep_holdingNothing() {
        counted(CorpusAgentPairLaneTest::sleepHoldingNothing);
    }

    // --- Blocking I/O under a lock (#2185) ------------------------------------------------------

    /**
     * Reads a file inside a synchronized method, so every other caller waits on the disk.
     *
     * <p>As with the sleep pair, the two rows differ only in where the monitor is taken: the woven
     * {@code Files.readString} is the same call site in both.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingIo_fileReadHoldingTheMonitor() {
        counted(CorpusAgentPairLaneTest::readSettingsHoldingTheClassMonitor);
    }

    /** The same read made before the monitor is taken to publish it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_blockingIo_fileReadBeforeTheMonitor() {
        counted(CorpusAgentPairLaneTest::readSettingsThenPublish);
    }

    // --- Writes on one asynchronous socket from every thread (#2190) --------------------------

    /** The connected pair the asynchronous-channel rows write through; the server end drains it. */
    private static final java.nio.channels.AsynchronousSocketChannel ASYNC_WRITER = asyncWriter();

    /** The lock the silent twin writes under: a ReentrantLock, so a JDK 21 worker is not pinned. */
    private static final ReentrantLock ASYNC_WRITERS = new ReentrantLock();

    private static java.nio.channels.AsynchronousSocketChannel asyncWriter() {
        try {
            java.nio.channels.ServerSocketChannel server = java.nio.channels.ServerSocketChannel.open()
                    .bind(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0));
            java.nio.channels.AsynchronousSocketChannel channel = java.nio.channels.AsynchronousSocketChannel.open();
            channel.connect(server.getLocalAddress()).get(10, java.util.concurrent.TimeUnit.SECONDS);
            java.nio.channels.SocketChannel peer = server.accept();
            Thread drain = new Thread(() -> {
                java.nio.ByteBuffer sink = java.nio.ByteBuffer.allocate(8192);
                try {
                    while (peer.read(sink) >= 0) {
                        sink.clear();
                    }
                } catch (IOException e) {
                    // the JVM is ending
                }
            }, "corpus-async-drain");
            drain.setDaemon(true);
            drain.start();
            return channel;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException | java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes one frame and waits for it. */
    private static void writeFrameAndWait() {
        try {
            ASYNC_WRITER.write(java.nio.ByteBuffer.wrap(new byte[] {1, 2, 3, 4}))
                    .get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.nio.channels.WritePendingException e) {
            lastSettings = "overlapped"; // the writes met; the finding does not depend on it
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Every thread writes a frame to one asynchronous socket and waits for it, with nothing keeping
     * another thread from writing meanwhile: one write may be pending per channel.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_asyncChannel_everyThreadWritesTheSocket() {
        counted(CorpusAgentPairLaneTest::writeFrameAndWait);
    }

    /** The same awaited writes, each inside one lock every thread shares. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_asyncChannel_writesUnderOneLock() {
        counted(() -> {
            ASYNC_WRITERS.lock();
            try {
                writeFrameAndWait();
            } finally {
                ASYNC_WRITERS.unlock();
            }
        });
    }

    // --- An attempt that writes after its deadline (#2186) ------------------------------------

    /** The ledger the bounded attempts are handed. */
    private static final java.util.Map<String, Integer> PAYMENTS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Charges through an attempt bounded by a 2 ms {@code orTimeout} that takes 40 ms, waits for the
     * attempt to finish, and lets it write the ledger unless {@code checks} and its future is done.
     */
    /** A thread per payment attempt, so no attempt queues behind another one's sleep (#2186). */
    private static final java.util.concurrent.ExecutorService ATTEMPTS =
            java.util.concurrent.Executors.newCachedThreadPool(r -> {
                Thread attempt = new Thread(r, "corpus-payment-attempt");
                attempt.setDaemon(true);
                return attempt;
            });

    private static void chargeBounded(boolean checks) {
        java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>> self =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch finished = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CompletableFuture<String> attempt = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            started.countDown();
            try {
                Thread.sleep(60);
                boolean late = self.get() != null && self.get().isDone();
                if (!checks || !late) {
                    PAYMENTS.merge(Thread.currentThread().getName(), 1, Integer::sum);
                }
                return "charged";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            } finally {
                finished.countDown();
            }
        }, ATTEMPTS);
        // The deadline goes on once the attempt runs: a future its timeout completes before the
        // task starts never runs the supplier at all (AsyncSupply skips a completed dependent).
        try {
            started.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        java.util.concurrent.CompletableFuture<String> bounded = attempt.orTimeout(5, java.util.concurrent.TimeUnit.MILLISECONDS);
        self.set(bounded);
        try {
            bounded.join();
        } catch (java.util.concurrent.CompletionException timedOut) {
            // The caller gives up; the attempt runs on.
        }
        try {
            finished.await(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The tenant a request keeps in an inheritable thread-local (#2187). */
    private static final InheritableThreadLocal<String> TENANT = new InheritableThreadLocal<>();

    /** One long-lived audit worker, started before any request set a tenant (#2187). */
    private static final java.util.concurrent.ExecutorService AUDIT_POOL = auditPool();

    /**
     * The worker is started with {@code prestartAllCoreThreads}, not by submitting a task: this runs
     * in the class's static initializer, and a lambda of this class run on the worker would wait
     * for that initializer to finish while the initializer waits for the task.
     */
    private static java.util.concurrent.ExecutorService auditPool() {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(1, 1,
                0L, java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                    Thread worker = new Thread(r, "corpus-audit");
                    worker.setDaemon(true);
                    return worker;
                });
        pool.prestartAllCoreThreads();
        return pool;
    }

    /**
     * Sets this request's tenant and audits on the long-lived pool; with {@code propagates} the task
     * first sets the tenant its submitter captured, as a propagating executor wrapper does.
     */
    private static void auditTenant(boolean propagates) {
        String tenant = Thread.currentThread().getName();
        TENANT.set(tenant);
        try {
            AUDIT_POOL.submit(() -> {
                if (propagates) {
                    TENANT.set(tenant);
                }
                return "audit for " + TENANT.get();
            }).get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException(e);
        } finally {
            TENANT.remove();
        }
    }

    /** Each request's audit task reads a tenant the pool's worker never inherited. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_contextLoss_auditTaskReadsTheInheritableTenant() {
        counted(() -> auditTenant(false));
    }

    /** The same audit task sets the tenant its submitter captured before reading it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_contextLoss_auditTaskRestoresTheTenant() {
        counted(() -> auditTenant(true));
    }

    /** Every thread's attempt merges into the ledger it was handed after its caller gave up. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deadline_attemptWritesAfterItsOrTimeout() {
        counted(() -> chargeBounded(false));
    }

    /** The same attempt asks its bounded future first and skips the write once the caller gave up. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deadline_attemptChecksItsFutureFirst() {
        counted(() -> chargeBounded(true));
    }

    // --- A listener from another class notified under the dispatcher's monitor (#2184) --------

    /** The bus every thread of the alien-call pair publishes on, with a listener from another package. */
    private static final CorpusListenerBus BUS = new CorpusListenerBus(
            com.example.corpus.audit.CorpusAuditListener.create());

    /**
     * Every thread publishes on a bus that notifies its listener under the bus's monitor; the
     * listener, declared in another package, takes a lock of its own there.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_alienCall_listenerNotifiedUnderTheBusMonitor() {
        counted(BUS::publishUnderTheLock);
    }

    /** The same bus and listener, notified from a copy after the bus's monitor was released. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_alienCall_listenerNotifiedAfterTheMonitor() {
        counted(BUS::publishAfterTheLock);
    }

    // --- A mapped segment unmapped after a reader thread's use (#2191) ------------------------

    private static final sun.misc.Unsafe UNSAFE = theUnsafe();

    private static sun.misc.Unsafe theUnsafe() {
        try {
            java.lang.reflect.Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Maps a fresh segment, has a reader thread read it and say so in an opaque flag, waits with
     * {@code waitForReader}, and unmaps the segment through the cleaner.
     */
    private static void mapReadAndUnmap(java.util.function.BiConsumer<Thread, AtomicBoolean> waitForReader) {
        java.nio.MappedByteBuffer segment;
        try {
            java.nio.file.Path file = java.nio.file.Files.createTempFile("corpus-segment", ".bin");
            file.toFile().deleteOnExit();
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file,
                    java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
                segment = channel.map(java.nio.channels.FileChannel.MapMode.READ_WRITE, 0, 64);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        AtomicBoolean read = new AtomicBoolean();
        Thread reader = new Thread(() -> {
            if (segment.getInt(0) != 0) {
                throw new IllegalStateException("a fresh segment reads zeros");
            }
            read.setOpaque(true);
        }, "corpus-segment-reader");
        reader.start();
        waitForReader.accept(reader, read);
        UNSAFE.invokeCleaner(segment);
    }

    /**
     * The closer waits until the reader has set an opaque flag and then unmaps: the read has
     * finished, so nothing faults here, but an opaque access is no synchronization action, so no
     * happens-before edge orders the unmap after the read. A closer that waits a pause, or polls a
     * status nothing publishes, is the same unordered unmap with the fault left to the schedule.
     * Thread.getState would not do: whoever finds a thread TERMINATED comes after its last action
     * (JLS 17.4.4), as after an isAlive that answers false.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mappedBuffer_unmapsOnceTheReaderLooksDone() {
        counted(() -> mapReadAndUnmap((reader, read) -> {
            while (!read.getOpaque()) {
                Thread.onSpinWait();
            }
        }));
    }

    /**
     * The same segment and the same wait, after joining the reader: the join orders the unmap
     * after the read, and the wait then passes at once.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mappedBuffer_unmapsAfterJoiningTheReader() {
        counted(() -> mapReadAndUnmap((reader, read) -> {
            try {
                reader.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            while (!read.getOpaque()) {
                Thread.onSpinWait();
            }
        }));
    }

    // --- One selector's key set used from every thread (#2189) --------------------------------

    /** The selector every thread of the selector pair polls. */
    private static final java.nio.channels.Selector SHARED_SELECTOR = sharedSelector();

    /** The monitor the silent twin polls the selector under. */
    private static final Object SELECTOR_LOOP = new Object();

    private static java.nio.channels.Selector sharedSelector() {
        try {
            return java.nio.channels.Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Selects without blocking and clears the selected keys, as an event loop's tick does. */
    private static void pollSharedSelector() {
        try {
            SHARED_SELECTOR.selectNow();
            SHARED_SELECTOR.selectedKeys().clear();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Every thread ticks the same selector's loop: a selector's key sets are not thread-safe, so a
     * clear on one thread while another selects corrupts the set or throws.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_selector_everyThreadTicksTheLoop() {
        counted(CorpusAgentPairLaneTest::pollSharedSelector);
    }

    /** The same ticks taken only inside one monitor every thread shares. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_selector_ticksUnderOneMonitor() {
        counted(() -> {
            synchronized (SELECTOR_LOOP) {
                pollSharedSelector();
            }
        });
    }

    // --- File locks two threads of one JVM take (#2188) ---------------------------------------

    /** The file the file-lock pair locks. */
    private static final Path JOURNAL_FILE = journalFile();

    /** The JVM lock the silent twin serializes its file locks with. */
    private static final ReentrantLock JOURNAL_WRITERS = new ReentrantLock();

    private static Path journalFile() {
        try {
            Path file = java.nio.file.Files.createTempFile("corpus-journal", ".log");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Locks the whole journal through a channel of this call's own, as each appender does. */
    private static void lockJournalThroughOwnChannel() {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(JOURNAL_FILE,
                java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = channel.lock()) {
            lastSettings = lock.isValid() ? "locked" : "";
        } catch (java.nio.channels.OverlappingFileLockException e) {
            lastSettings = "overlapped"; // the race itself; the finding does not depend on hitting it
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Every thread locks the journal through its own channel with no JVM lock in common: a
     * {@code FileLock} belongs to the JVM, so the holds throw whenever they meet.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_fileLock_ownChannelPerThread() {
        counted(CorpusAgentPairLaneTest::lockJournalThroughOwnChannel);
    }

    /** The same file locks taken only inside a {@code ReentrantLock} every thread shares. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_fileLock_underOneJvmLock() {
        counted(() -> {
            JOURNAL_WRITERS.lock();
            try {
                lockJournalThroughOwnChannel();
            } finally {
                JOURNAL_WRITERS.unlock();
            }
        });
    }

    // --- A JCTools hand-off, through netty's shaded copy (#692) --------------------------------

    /** What changes hands. Its field is woven because this file is. */
    private static final class HandedOver {
        int touched;
    }

    /**
     * The real JCTools queue, typed to the interface: the weaver matches an
     * {@code INVOKEINTERFACE} on {@code MessagePassingQueue} by name, shaded or not.
     */
    private static final MessagePassingQueue<HandedOver> HAND_OVER_QUEUE = new MpscArrayQueue<>(64);

    /** An MPSC queue has one consumer at a time; this makes it so without guarding any field. */
    private static final Object SINGLE_CONSUMER = new Object();

    private static HandedOver pollHandedOver() {
        synchronized (SINGLE_CONSUMER) {
            return HAND_OVER_QUEUE.poll();
        }
    }

    /**
     * Lines the round's workers up between the steps of a hand-off.
     *
     * <p>Without it each worker finishes its few instructions before the next one starts, polls
     * the object it offered itself, and no object ever changes hands: both rows are then silent
     * for a reason that has nothing to do with the detector, which is what the first run of this
     * pair measured.
     */
    private static final CyclicBarrier HAND_OVER_STEP = new CyclicBarrier(THREADS);

    private static void everyWorkerIsHere() throws InterruptedException {
        try {
            HAND_OVER_STEP.await(10, TimeUnit.SECONDS);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new AssertionError("a hand-off row lost a worker between its steps", e);
        }
    }

    /**
     * One hand-off: offer an object, take whichever one comes out, and write to it.
     *
     * <p>Every worker offers before any polls, and every worker has polled before the offerer's
     * second write, so that write lands in the generation the taker opened. The previous-owner
     * excuse (#557) covers a generation a later take closed, and nothing takes these objects twice.
     *
     * <p>The taker writes after the second rendezvous, not before it. {@code CyclicBarrier.await}
     * is a happens-before edge (#1246), so a taker's write made before it would be ordered before
     * the offerer's second write and the firing row would be race-free. After it, the two writes
     * have nothing in common but the barrier both have already passed.
     */
    private static void handOver(boolean offererWritesAgain) throws InterruptedException {
        HandedOver mine = new HandedOver();
        mine.touched++;
        HAND_OVER_QUEUE.offer(mine);
        everyWorkerIsHere();
        HandedOver theirs = pollHandedOver();
        // Compares references only, so it touches no field and no collection the agent weaves.
        CorpusRecorder.noteHandOff(theirs != null && theirs != mine);
        everyWorkerIsHere();
        if (theirs != null) {
            theirs.touched++;
        }
        if (offererWritesAgain) {
            mine.touched++;
        }
    }

    /** Offers an object and writes to it again after somebody else has taken it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jctoolsHandOff_offererWritesAfterTheOffer() {
        counted(() -> handOver(true));
    }

    /** The same offer and the same poll, and the offerer lets go of what it offered. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jctoolsHandOff_offererLetsGo() {
        counted(() -> handOver(false));
    }

    // --- A reference count that frees what its holders wrote (#2266) ---------------------------

    /** A buffer its first holder made, with one part for each worker of the round. */
    private static final class CountedBuffer {
        final AtomicInteger references = new AtomicInteger(1);
        final HandedOver[] parts = new HandedOver[THREADS];

        CountedBuffer() {
            for (int i = 0; i < THREADS; i++) {
                parts[i] = new HandedOver();
            }
        }
    }

    private static final ConcurrentMap<Integer, CountedBuffer> COUNTED_BUFFERS = new ConcurrentHashMap<>();

    private static final AtomicInteger COUNTED_BUFFER_TICKETS = new AtomicInteger();

    private static final ConcurrentMap<Integer, CountedBuffer> EARLY_FREED_BUFFERS = new ConcurrentHashMap<>();

    private static final AtomicInteger EARLY_FREED_BUFFER_TICKETS = new AtomicInteger();

    /** Five workers retain the round's buffer, all write a part and release, and one resets every part. */
    private static void freeWhatTheHoldersWrote(ConcurrentMap<Integer, CountedBuffer> buffers, AtomicInteger tickets,
                                                int freedAt) throws InterruptedException {
        int ticket = tickets.getAndIncrement();
        CountedBuffer buffer = buffers.computeIfAbsent(ticket / THREADS, round -> new CountedBuffer());
        everyWorkerIsHere();
        if (ticket % THREADS != 0) {
            buffer.references.incrementAndGet();
        }
        everyWorkerIsHere();
        buffer.parts[ticket % THREADS].touched++;
        if (buffer.references.decrementAndGet() == freedAt) {
            for (HandedOver part : buffer.parts) {
                part.touched++;
            }
        }
    }

    /** The buffer is reset with one holder left, which may still be writing its part. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_referenceCount_freedOneReleaseEarly() {
        counted(() -> freeWhatTheHoldersWrote(EARLY_FREED_BUFFERS, EARLY_FREED_BUFFER_TICKETS, 1));
    }

    /** The last release resets the buffer, after every other holder in any schedule. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_referenceCount_freedByTheLastRelease() {
        counted(() -> freeWhatTheHoldersWrote(COUNTED_BUFFERS, COUNTED_BUFFER_TICKETS, 0));
    }

    // --- Object.wait and notifyAll -----------------------------------------------------------

    /** The monitor both wait rows signal and wait on. */
    private static final Object HAND_OFF = new Object();

    /** The predicate both wait rows test. Nothing sets it, so every wait runs out. */
    private static boolean handedOff;

    /**
     * Signals, then waits behind an {@code if} (#694).
     *
     * <p>The first {@code notifyAll} of a round finds nobody waiting, and the last thread to wait
     * in the round receives none, so that wait needed a signal that was already gone. The woven
     * {@code wait} and {@code notifyAll} are the detector's only input.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_wait_behindAnIf() {
        counted(() -> {
            synchronized (HAND_OFF) {
                HAND_OFF.notifyAll();
            }
            synchronized (HAND_OFF) {
                if (!handedOff) {
                    HAND_OFF.wait(3);
                }
            }
        });
    }

    /** The same signal and the same timed wait, inside the loop that re-tests the predicate. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_wait_insideAPredicateLoop() {
        counted(() -> {
            synchronized (HAND_OFF) {
                HAND_OFF.notifyAll();
            }
            synchronized (HAND_OFF) {
                int polls = 0;
                while (!handedOff && polls++ < 2) {
                    HAND_OFF.wait(3);
                }
            }
        });
    }

    /** A gate with its flag, as the spurious wakeup rows wait on it; nothing opens it. */
    private static final class Gate {
        boolean open;
    }

    /**
     * Waits for a gate behind an {@code if} (#1255).
     *
     * <p>Structural: the gate is the body's own and no thread signals it, so the timed wait runs out
     * and the body proceeds with the gate still shut, which is what a spurious wakeup does to the
     * same code. No notify is involved, so the missed-signal rule has nothing to say about it.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_wait_gateCheckedOnce() {
        counted(() -> {
            Gate gate = new Gate();
            synchronized (gate) {
                if (!gate.open) {
                    gate.wait(2);
                }
            }
        });
    }

    /** The same gate and timed wait, inside a bounded loop that re-tests the flag after waking. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_wait_gateRecheckedInALoop() {
        counted(() -> {
            Gate gate = new Gate();
            synchronized (gate) {
                int polls = 0;
                while (!gate.open && polls++ < 2) {
                    gate.wait(2);
                }
            }
        });
    }

    /** The lock both condition rows signal and await under. */
    private static final ReentrantLock HAND_OFF_LOCK = new ReentrantLock();

    /** The condition both rows signal and await. Nothing sets the state, so every await runs out. */
    private static final Condition HAND_OFF_READY = HAND_OFF_LOCK.newCondition();

    /** Signals the condition under its lock. */
    private static void signalHandOff() {
        HAND_OFF_LOCK.lock();
        try {
            HAND_OFF_READY.signalAll();
        } finally {
            HAND_OFF_LOCK.unlock();
        }
    }

    /**
     * Signals, then awaits behind an {@code if} (#1255).
     *
     * <p>The {@code Condition} form of {@code agent_wait_behindAnIf}: the first {@code signalAll} of
     * a round finds nobody waiting, and the last thread to await in the round receives none, so
     * that await needed a signal that was already gone. The woven await and signal are the
     * detector's only input.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_condition_awaitedOnce() {
        counted(() -> {
            signalHandOff();
            HAND_OFF_LOCK.lock();
            try {
                if (!handedOff) {
                    HAND_OFF_READY.await(3, TimeUnit.MILLISECONDS);
                }
            } finally {
                HAND_OFF_LOCK.unlock();
            }
        });
    }

    /** The same signal and the same timed await, inside the loop that re-tests the state. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_condition_awaitedInALoop() {
        counted(() -> {
            signalHandOff();
            HAND_OFF_LOCK.lock();
            try {
                int polls = 0;
                while (!handedOff && polls++ < 2) {
                    HAND_OFF_READY.await(3, TimeUnit.MILLISECONDS);
                }
            } finally {
                HAND_OFF_LOCK.unlock();
            }
        });
    }

    // --- AtomicReference compare-and-set, the A-B-A (#817) -------------------------------------

    /**
     * A lock-free stack node. A stack that reuses its nodes rewrites {@code next} when it pushes
     * one back, and a node that comes back over a different {@code next} is what makes an A-B-A of
     * the head hurt: a swap computed from the old {@code next} puts a popped node back (#1325).
     */
    private static final class AbaNode {

        AbaNode next;
        private final String name;

        AbaNode(String name, AbaNode next) {
            this.name = name;
            this.next = next;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static final AbaNode ABA_C = new AbaNode("C", null);

    private static final AbaNode ABA_B = new AbaNode("B", ABA_C);

    private static final AbaNode ABA_A = new AbaNode("A", ABA_B);

    /** The head both A-B-A rows read, pop, push back and swap. */
    private static final AtomicReference<AbaNode> ABA_HEAD = new AtomicReference<>(ABA_A);

    /** Hands out one toggler per round: the round's six executions draw six tickets in lockstep. */
    private static final AtomicInteger ABA_TICKETS = new AtomicInteger();

    /**
     * One round of the A-B-A: one worker takes the head away and brings it back, the others read
     * the head and its {@code next} and then swap the head for that {@code next}, as a pop does.
     * {@code toggle} is how the head goes and comes back, and {@code toggleFirst} whether that
     * runs before the reads or between the reads and the swaps.
     *
     * <p>The first swap of a round succeeds and the rest fail. The stack is put back afterwards,
     * so every round starts from A, B, C. Nothing is recorded: the woven {@code get},
     * {@code compareAndSet} and {@code set} are the detector's only input.
     */
    private static void abaRound(Runnable toggle, boolean toggleFirst) throws InterruptedException {
        boolean toggler = ABA_TICKETS.getAndIncrement() % THREADS == 0;
        if (toggler && toggleFirst) {
            toggle.run();
        }
        everyWorkerIsHere();
        AbaNode seen = ABA_HEAD.get();
        AbaNode next = seen.next;
        everyWorkerIsHere();
        if (toggler && !toggleFirst) {
            toggle.run();
        }
        everyWorkerIsHere();
        if (!toggler) {
            ABA_HEAD.compareAndSet(seen, next);
        }
        everyWorkerIsHere();
        if (toggler) {
            ABA_A.next = ABA_B;
            ABA_HEAD.set(ABA_A);
        }
        everyWorkerIsHere();
    }

    /**
     * Pops A and B and pushes A back over C, as a stack that reuses its nodes does. A swap of the
     * head for the {@code next} read before this puts the popped B back on the stack.
     */
    private static void popTwoAndPushTheFirstBack() {
        AbaNode first = ABA_HEAD.get();
        ABA_HEAD.compareAndSet(first, first.next);
        AbaNode second = ABA_HEAD.get();
        ABA_HEAD.compareAndSet(second, second.next);
        AbaNode rest = ABA_HEAD.get();
        first.next = rest;
        ABA_HEAD.compareAndSet(rest, first);
    }

    /**
     * Pushes a new node and pops it again, as two operations of a stack that allocates a node
     * per push. The head comes back to the node it was, and that node is untouched.
     */
    private static void pushAFreshNodeAndPopIt() {
        AbaNode head = ABA_HEAD.get();
        AbaNode fresh = new AbaNode("fresh", head);
        ABA_HEAD.compareAndSet(head, fresh);
        ABA_HEAD.compareAndSet(fresh, fresh.next);
    }

    /**
     * Reads the head and its next, lets another worker pop two nodes and push the first back,
     * then swaps.
     *
     * <p>The swap expects the node it read and finds it, although the stack moved underneath it:
     * the A-B-A a stack that reuses nodes suffers.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_abaStack_nodePushedBackAfterTheRead() {
        counted(() -> abaRound(CorpusAgentPairLaneTest::popTwoAndPushTheFirstBack, false));
    }

    /**
     * The same pop, push back, read and swap, with the pop and push back before the read.
     *
     * <p>Recorded by hand, a toggle recorded after a read it ran before reads as this pair's
     * firing half (#810). Woven, each record is taken inside its operation (#817).
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_abaStack_nodePushedBackBeforeTheRead() {
        counted(() -> abaRound(CorpusAgentPairLaneTest::popTwoAndPushTheFirstBack, true));
    }

    /**
     * The head goes away and comes back between the read and the swap, as in the firing row, but
     * by a push of a new node and a pop of it (#1325).
     *
     * <p>This is every pop of a stack that allocates a node per push: the head it read came back,
     * and the node's {@code next} is what it read, so the swap is right.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_abaStack_freshNodePushedAndPoppedAfterTheRead() {
        counted(() -> abaRound(CorpusAgentPairLaneTest::pushAFreshNodeAndPopIt, false));
    }

    private static final AbaNode PAIR_D = new AbaNode("D", null);

    private static final AbaNode PAIR_C = new AbaNode("C", PAIR_D);

    private static final AbaNode PAIR_B = new AbaNode("B", PAIR_C);

    private static final AbaNode PAIR_A = new AbaNode("A", PAIR_B);

    /** The head of the two rows whose second node changes (#1326). */
    private static final AtomicReference<AbaNode> PAIR_HEAD = new AtomicReference<>(PAIR_A);

    private static final AtomicInteger PAIR_TICKETS = new AtomicInteger();

    /**
     * One round in which one worker pops A, B and C and pushes B back over D and A back over B,
     * while the others hold a read of the head. The head and its {@code next} are then what they
     * were and {@code B.next} is not. {@code popTwo} says whether a swap installs
     * {@code head.next.next}, as a pop of two nodes does, or {@code head.next}.
     */
    private static void secondNodeRound(boolean popTwo) throws InterruptedException {
        boolean toggler = PAIR_TICKETS.getAndIncrement() % THREADS == 0;
        everyWorkerIsHere();
        AbaNode seen = PAIR_HEAD.get();
        AbaNode update = popTwo ? seen.next.next : seen.next;
        everyWorkerIsHere();
        if (toggler) {
            PAIR_HEAD.compareAndSet(PAIR_A, PAIR_B);
            PAIR_HEAD.compareAndSet(PAIR_B, PAIR_C);
            PAIR_HEAD.compareAndSet(PAIR_C, PAIR_D);
            PAIR_B.next = PAIR_D;
            PAIR_HEAD.compareAndSet(PAIR_D, PAIR_B);
            PAIR_HEAD.compareAndSet(PAIR_B, PAIR_A);
        }
        everyWorkerIsHere();
        if (!toggler) {
            PAIR_HEAD.compareAndSet(seen, update);
        }
        everyWorkerIsHere();
        if (toggler) {
            PAIR_B.next = PAIR_C;
            PAIR_HEAD.set(PAIR_A);
        }
        everyWorkerIsHere();
    }

    /** A pop of two nodes whose second no longer leads where it did: the popped C is back (#1326). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_abaStack_twoPoppedAfterTheSecondNodeMoved() {
        counted(() -> secondNodeRound(true));
    }

    /** The same history and a pop of one node, whose {@code next} is what the swap read (#1326). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_abaStack_onePoppedAfterTheSecondNodeMoved() {
        counted(() -> secondNodeRound(false));
    }

    // --- synchronized on a non-final instance field (#793) --------------------------------------

    /**
     * A holder whose lock field is not final. {@code synchronized (lock)} inside an instance
     * method is the shape the weaver reads the owner from: a load of {@code this}, the field, the
     * monitor entry.
     */
    static final class LockHolder {
        private Object lock = new Object();
        private int count;

        void increment() {
            synchronized (lock) {
                count++;
            }
        }

        void swapLock() {
            lock = new Object();
        }
    }

    private static final LockHolder SHARED_LOCK_HOLDER = new LockHolder();

    private static final AtomicInteger LOCK_SWAP_TICKETS = new AtomicInteger();

    /**
     * Every worker increments under the shared holder's lock, and one a round replaces the lock
     * first, so the holder is entered on a new monitor every round.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_synchronized_onALockOneOwnerReassigns() {
        if (LOCK_SWAP_TICKETS.getAndIncrement() % THREADS == 0) {
            SHARED_LOCK_HOLDER.swapLock();
        }
        SHARED_LOCK_HOLDER.increment();
    }

    /**
     * The same holder, block and swap, with a holder per worker: the swap lands before the
     * holder's first entry, so each holder is entered on one monitor only.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_synchronized_onALockPerOwner() {
        LockHolder mine = new LockHolder();
        if (LOCK_SWAP_TICKETS.getAndIncrement() % THREADS == 0) {
            mine.swapLock();
        }
        mine.increment();
        mine.increment();
    }

    // --- containsKey then put on a ConcurrentHashMap ------------------------------------------

    private static final ConcurrentMap<String, Object> RACED_FILL = new ConcurrentHashMap<>();

    private static final ConcurrentMap<String, Object> GUARDED_FILL = new ConcurrentHashMap<>();

    private static final AtomicInteger RACED_FILL_TICKETS = new AtomicInteger();

    private static final AtomicInteger GUARDED_FILL_TICKETS = new AtomicInteger();

    /**
     * Fills the round's key if it is absent, with a value of the worker's own.
     *
     * <p>The key is the round's, so every round starts absent. Unguarded, every worker checks
     * before any puts, which is the interleaving that loses all but one of the values; guarded,
     * the check and the put happen under the map's own monitor and the first worker's put is
     * what every later check sees.
     */
    private static void fillTheRoundsKey(ConcurrentMap<String, Object> map, AtomicInteger tickets,
                                         boolean underTheMapsMonitor) throws InterruptedException {
        String key = "round-" + tickets.getAndIncrement() / THREADS;
        everyWorkerIsHere();
        if (underTheMapsMonitor) {
            synchronized (map) {
                if (!map.containsKey(key)) {
                    map.put(key, new Object());
                }
            }
            everyWorkerIsHere();
            return;
        }
        boolean present = map.containsKey(key);
        everyWorkerIsHere();
        if (!present) {
            map.put(key, new Object());
        }
    }

    /**
     * Every worker checks the round's key, finds it absent, and puts an object of its own.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_concurrentMap_containsKeyThenPutRacing() {
        counted(() -> fillTheRoundsKey(RACED_FILL, RACED_FILL_TICKETS, false));
    }

    /**
     * The same containsKey and put, under the map's own monitor, so no second worker can land
     * between the check and the put.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_concurrentMap_containsKeyThenPutUnderItsMonitor() {
        counted(() -> fillTheRoundsKey(GUARDED_FILL, GUARDED_FILL_TICKETS, true));
    }

    // --- a value put back over an invalidation (#1945) ----------------------------------------

    private static final ConcurrentMap<String, Object> STALE_CACHE = new ConcurrentHashMap<>();

    private static final AtomicInteger STALE_CACHE_TICKETS = new AtomicInteger();

    private static final ConcurrentMap<String, Object> RELOADED_CACHE = new ConcurrentHashMap<>();

    private static final AtomicInteger RELOADED_CACHE_TICKETS = new AtomicInteger();

    /**
     * One worker a round misses the round's key and puts what it loaded, and the other five remove
     * the key, or clear the map every other round, between the two. When {@code looksAgain} is set
     * the loader reads the key again after them, so its load is newer than the invalidation.
     */
    private static void loadAroundAnInvalidation(ConcurrentMap<String, Object> cache, AtomicInteger tickets,
                                                 boolean looksAgain) throws InterruptedException {
        int ticket = tickets.getAndIncrement();
        boolean loader = ticket % THREADS == 0;
        int round = ticket / THREADS;
        String key = "round-" + round;
        everyWorkerIsHere();
        boolean missed = loader && cache.get(key) == null;
        everyWorkerIsHere();
        if (!loader) {
            if (round % 2 == 0) {
                cache.remove(key);
            } else {
                cache.clear();
            }
        }
        everyWorkerIsHere();
        if (missed && (!looksAgain || cache.get(key) == null)) {
            cache.put(key, new Object());
        }
    }

    /** The value loaded before the invalidation is put back after it, as MyBatis did (#1945). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_cacheMap_putBackOverAnInvalidation() {
        counted(() -> loadAroundAnInvalidation(STALE_CACHE, STALE_CACHE_TICKETS, false));
    }

    /** The same calls with a second look after the invalidation, so nothing stale goes in (#1945). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_cacheMap_loadedAgainAfterAnInvalidation() {
        counted(() -> loadAroundAnInvalidation(RELOADED_CACHE, RELOADED_CACHE_TICKETS, true));
    }

    // --- an entry a clear throws away unseen (#2013) ------------------------------------------

    private static final ConcurrentMap<String, AtomicInteger> CLEARED_SESSIONS = new ConcurrentHashMap<>();

    private static final AtomicInteger CLEARED_SESSIONS_TICKETS = new AtomicInteger();

    private static final ConcurrentMap<String, AtomicInteger> LOCKED_SESSIONS = new ConcurrentHashMap<>();

    private static final AtomicInteger LOCKED_SESSIONS_TICKETS = new AtomicInteger();

    private static void closeAll(ConcurrentMap<String, AtomicInteger> sessions) {
        for (AtomicInteger session : sessions.values()) {
            session.set(0);
        }
    }

    /** The clear takes sessions opened after the walk, as Quarkus ArC's destroy took beans (#2013). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sessionMap_walkedThenCleared() {
        counted(() -> {
            int ticket = CLEARED_SESSIONS_TICKETS.getAndIncrement();
            boolean closes = ticket % THREADS == 0;
            everyWorkerIsHere();
            if (closes) {
                closeAll(CLEARED_SESSIONS);
            }
            everyWorkerIsHere();
            if (!closes) {
                CLEARED_SESSIONS.put("session-" + ticket, new AtomicInteger(1));
            }
            everyWorkerIsHere();
            if (closes) {
                CLEARED_SESSIONS.clear();
            }
        });
    }

    /** Walk and clear are one step to whoever opens a session, so none goes unclosed (#2013). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sessionMap_walkedAndClearedUnderTheLock() {
        counted(() -> {
            int ticket = LOCKED_SESSIONS_TICKETS.getAndIncrement();
            everyWorkerIsHere();
            synchronized (LOCKED_SESSIONS) {
                if (ticket % THREADS == 0) {
                    closeAll(LOCKED_SESSIONS);
                    LOCKED_SESSIONS.clear();
                } else {
                    LOCKED_SESSIONS.put("session-" + ticket, new AtomicInteger(1));
                }
            }
        });
    }

    // --- An executor the body creates, and a future it discards -------------------------------

    /**
     * The pools the leaking row leaves running, shut down once the lane is over: after every row's
     * analysis, which is when the leak is judged.
     */
    private static final Queue<ExecutorService> LEFT_RUNNING = new ConcurrentLinkedQueue<>();

    private static final AtomicInteger POOL_TICKETS = new AtomicInteger();

    private static final AtomicInteger CLOSED_POOL_TICKETS = new AtomicInteger();

    /**
     * Built in a static initializer, so the agent does not declare it as any run's own: a static
     * pool lives as long as its class. The discarded-future rows submit to it.
     */
    private static final ExecutorService SHARED_POOL = Executors.newFixedThreadPool(2);

    /**
     * One worker a round creates a pool through {@code Executors}, runs a task on it and, when
     * {@code shutDown}, closes it with {@code shutdown} and {@code awaitTermination}.
     */
    private static void runOnANewPool(AtomicInteger tickets, boolean shutDown)
            throws InterruptedException {
        if (tickets.getAndIncrement() % THREADS != 0) {
            return;
        }
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            pool.submit(() -> { }).get();
        } catch (ExecutionException e) {
            throw new AssertionError("an empty task failed", e);
        }
        if (shutDown) {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "the pool did not terminate");
        } else {
            LEFT_RUNNING.add(pool);
        }
    }

    /**
     * One worker a round creates a pool, hands it a task and leaves it running.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_executor_createdAndLeftRunning() {
        counted(() -> runOnANewPool(POOL_TICKETS, false));
    }

    /**
     * The same pool, task and get, closed before the body ends with shutdown and awaitTermination.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_executor_createdAndShutDown() {
        counted(() -> runOnANewPool(CLOSED_POOL_TICKETS, true));
    }

    /** A task that fails, which is what makes a dropped future lose something. */
    private static void failingTask() {
        throw new IllegalStateException("a failure only the future holds");
    }

    /**
     * Every worker submits a failing task to the shared pool and drops the future: the call is a
     * statement, so its result is popped and the exception reaches nobody.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_failingSubmitDiscarded() {
        SHARED_POOL.submit(CorpusAgentPairLaneTest::failingTask);
    }

    /**
     * Every worker schedules a failing one-shot task on the shared scheduler and drops the future,
     * the submit shape through schedule (#1281).
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_failingScheduleDiscarded() {
        SHARED_SCHEDULER.schedule(CorpusAgentPairLaneTest::failingTask, 1, TimeUnit.MILLISECONDS);
    }

    /** The same failing scheduled task, with the future kept and its exception read through get. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_failingScheduleInspected() {
        Future<?> future = SHARED_SCHEDULER.schedule(CorpusAgentPairLaneTest::failingTask, 1, TimeUnit.MILLISECONDS);
        counted(() -> readTheFailure(future));
    }

    /**
     * The same failing submit, with the future kept and its exception read through get.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_failingSubmitInspected() {
        Future<?> future = SHARED_POOL.submit(CorpusAgentPairLaneTest::failingTask);
        counted(() -> readTheFailure(future));
    }

    /** Made at class init, so no run owns it and only the periodic rows judge it. */
    private static final ScheduledExecutorService SHARED_SCHEDULER =
            Executors.newScheduledThreadPool(2);

    /**
     * Every worker schedules a heartbeat that throws on its first run and keeps only a local
     * future: the executor ends the schedule for good and the exception reaches nobody (#1254).
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_periodicTaskThrows() {
        counted(() -> awaitEnded(SHARED_SCHEDULER.scheduleAtFixedRate(
                CorpusAgentPairLaneTest::failingTask, 0, 1, TimeUnit.MILLISECONDS)));
    }

    /**
     * The same heartbeat catching its own exception, so the schedule keeps running until the body
     * cancels it after two runs.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_future_periodicTaskCatches() {
        counted(() -> {
            CountDownLatch twice = new CountDownLatch(2);
            ScheduledFuture<?> heartbeat = SHARED_SCHEDULER.scheduleAtFixedRate(() -> {
                try {
                    twice.countDown();
                    failingTask();
                } catch (IllegalStateException logged) {
                    // logged and carried on
                }
            }, 0, 1, TimeUnit.MILLISECONDS);
            if (!twice.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("the heartbeat stopped");
            }
            heartbeat.cancel(false);
        });
    }

    /** Waits, bounded, until the executor has ended a periodic task's schedule. */
    private static void awaitEnded(Future<?> future) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!future.isDone()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the schedule did not end");
            }
            Thread.sleep(1);
        }
    }

    /** Reads the failure a kept future holds, which is what keeping it is for. */
    private static void readTheFailure(Future<?> future) throws InterruptedException {
        try {
            future.get();
        } catch (ExecutionException expected) {
            // observed
        }
    }

    // --- CompletableFuture: a dropped failing root, a blocking callback, the common pool --------

    /**
     * Every worker starts a runAsync whose task throws, and drops the future: the call is a
     * statement, so its result is popped.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_failingRunAsyncDiscarded() {
        CompletableFuture.runAsync(CorpusAgentPairLaneTest::failingTask, SHARED_POOL);
    }

    /** The same failing runAsync, with the future kept and its failure read through get. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_failingRunAsyncJoined() {
        CompletableFuture<Void> future =
                CompletableFuture.runAsync(CorpusAgentPairLaneTest::failingTask, SHARED_POOL);
        counted(() -> readTheFailure(future));
    }

    // --- Common mistakes the woven path had no pair for: state left on a pool thread, a rejection
    //     dropped, a future left pending. Each detector's only pair recorded by hand until now.

    /** The value a task leaves behind for the next task on its thread. */
    private static final ThreadLocal<String> LEFT_SET = new ThreadLocal<>();

    /** The same per-request value, removed by every task that sets it. */
    private static final ThreadLocal<String> REMOVED = new ThreadLocal<>();

    private static final AtomicInteger REQUESTS = new AtomicInteger();

    /** Runs {@code task} on the shared pool and waits for it, as a request handler does. */
    private static void awaitOnSharedPool(Runnable task) throws InterruptedException {
        try {
            SHARED_POOL.submit(task).get();
        } catch (ExecutionException e) {
            throw new AssertionError("a pooled request failed", e.getCause());
        }
    }

    /**
     * Every task reads the request context and sets its own, and none removes it, so with two pool
     * threads and 240 tasks a later task reads what an earlier one left.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_threadLocal_leftSetOnAPoolThread() {
        counted(() -> awaitOnSharedPool(() -> {
            String inherited = LEFT_SET.get();
            LEFT_SET.set("request-" + REQUESTS.incrementAndGet());
            assertTrue(inherited == null || inherited.startsWith("request-"), inherited);
        }));
    }

    /** The same read and set, with the value removed in a finally block before the task ends. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_threadLocal_removedInAFinally() {
        counted(() -> awaitOnSharedPool(() -> {
            String inherited = REMOVED.get();
            REMOVED.set("request-" + REQUESTS.incrementAndGet());
            try {
                assertTrue(inherited == null || inherited.startsWith("request-"), inherited);
            } finally {
                REMOVED.remove();
            }
        }));
    }

    /**
     * Submits three tasks to a one-thread pool with {@code queue} behind it, dropping any rejection,
     * while the first task holds the thread. With a queue of one, the third submit has nowhere to
     * go whatever the timing: the first task is running, the second is queued.
     */
    private static void submitThreeDroppingRejections(BlockingQueue<Runnable> queue)
            throws InterruptedException {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int task = 0; task < 3; task++) {
                try {
                    pool.submit(() -> {
                        release.await();
                        return "done";
                    });
                } catch (RejectedExecutionException dropped) {
                    // The mistake: the task is gone and nothing says so.
                }
            }
        } finally {
            release.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "the pool did not terminate");
        }
    }

    /** A bounded pool saturated, its rejection caught and dropped by the submitting code. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_threadPool_rejectionCaughtAndDropped() {
        counted(() -> submitThreeDroppingRejections(new ArrayBlockingQueue<>(1)));
    }

    /** The same three submits to a pool with room for them, so there is nothing to drop. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_threadPool_queueHasRoom() {
        counted(() -> submitThreeDroppingRejections(new ArrayBlockingQueue<>(2)));
    }

    /**
     * Builds a future by hand and completes it on the path that works. Half the calls fail, and on
     * that path the future is completed only if {@code completeOnFailure} says so.
     */
    private static CompletableFuture<Integer> loadByHand(boolean completeOnFailure) {
        CompletableFuture<Integer> loaded = new CompletableFuture<>();
        try {
            if (REQUESTS.incrementAndGet() % 2 == 0) {
                throw new IllegalStateException("the load failed");
            }
            loaded.complete(1);
        } catch (IllegalStateException failure) {
            if (completeOnFailure) {
                loaded.completeExceptionally(failure);
            }
        }
        return loaded;
    }

    /** A caller that waits for the result and gives up after a moment. */
    private static void waitForAMoment(CompletableFuture<Integer> loaded) throws InterruptedException {
        try {
            loaded.get(1, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException noResult) {
            // left pending, or the load failed
        }
    }

    /** The failure path skips the completion, so anyone joining that future waits forever. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_failurePathLeavesItPending() {
        counted(() -> waitForAMoment(loadByHand(false)));
    }

    /** The same future, completed exceptionally on the failure path. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_failurePathCompletesIt() {
        counted(() -> waitForAMoment(loadByHand(true)));
    }

    /**
     * Runs a task on {@code outer} that submits to {@code inner} and waits briefly. On one pool the
     * nested task can never start, which the timeout turns from a hang into a row that finishes.
     */
    private static void taskWaitsOn(ExecutorService outer, ExecutorService inner)
            throws InterruptedException {
        try {
            outer.submit(() -> {
                Future<String> nested = inner.submit(() -> "done");
                try {
                    return nested.get(20, TimeUnit.MILLISECONDS);
                } catch (TimeoutException | ExecutionException waitEnded) {
                    return "gave up";
                }
            }).get();
        } catch (ExecutionException e) {
            throw new AssertionError("the outer task failed", e.getCause());
        } finally {
            outer.shutdownNow();
            inner.shutdownNow();
        }
    }

    /** A task waits on its own one-thread pool, the thread the nested task would need. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_executor_taskWaitsOnItsOwnPool() {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        counted(() -> taskWaitsOn(pool, pool));
    }

    /** The same wait on a second pool, so the nested task has a thread of its own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_executor_taskWaitsOnAnotherPool() {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        counted(() -> taskWaitsOn(pool, Executors.newSingleThreadExecutor()));
    }

    private static final AtomicInteger RACED_INT = new AtomicInteger();
    private static final AtomicInteger SINGLE_WRITER_INT = new AtomicInteger();
    private static final AtomicLong RACED_LONG = new AtomicLong();
    private static final AtomicLong SINGLE_WRITER_LONG = new AtomicLong();
    private static final AtomicInteger INT_TICKETS = new AtomicInteger();
    private static final AtomicInteger LONG_TICKETS = new AtomicInteger();

    /** {@return whether this body is the first of its round, so the one writer of a silent row} */
    private static boolean opensTheRound(AtomicInteger tickets) {
        return tickets.getAndIncrement() % THREADS == 0;
    }

    /** Every thread increments with a get and then a set, which is two calls and no atomicity. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicInteger_everyThreadGetsThenSets() {
        counted(() -> RACED_INT.set(RACED_INT.get() + 1));
    }

    /** The same get and set from one writer a round, with the others only reading. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicInteger_oneWriterGetsThenSets() {
        counted(() -> {
            int seen = SINGLE_WRITER_INT.get();
            if (opensTheRound(INT_TICKETS)) {
                SINGLE_WRITER_INT.set(seen + 1);
            }
        });
    }

    private static final AtomicInteger LOCKED_INT = new AtomicInteger();
    private static final ReentrantLock COUNT_LOCK = new ReentrantLock();

    /**
     * Every thread reads lock-free, then gets and sets under one lock: how Spring's segment count
     * and Jackson's weighted size are kept, each of which a run over the whole instance misjudged.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicInteger_lockFreeReadThenLockedGetAndSet() {
        counted(() -> {
            int hint = LOCKED_INT.get();
            COUNT_LOCK.lock();
            try {
                LOCKED_INT.set(LOCKED_INT.get() + (hint < 0 ? 0 : 1));
            } finally {
                COUNT_LOCK.unlock();
            }
        });
    }

    private static final AtomicReference<List<Integer>> RACED_LIST = new AtomicReference<>(List.of());
    private static final AtomicReference<List<Integer>> SINGLE_WRITER_LIST = new AtomicReference<>(List.of());
    private static final AtomicInteger LIST_TICKETS = new AtomicInteger();

    private static List<Integer> plusOne(List<Integer> list) {
        List<Integer> next = new ArrayList<>(list);
        next.add(next.size());
        return List.copyOf(next);
    }

    /** Every thread builds a new list from the current one and stores it (#1174). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicReference_everyThreadBuildsFromAGet() {
        counted(() -> RACED_LIST.set(plusOne(RACED_LIST.get())));
    }

    /** The same get and set from one writer a round, with the others only reading. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicReference_oneWriterBuildsFromAGet() {
        counted(() -> {
            List<Integer> seen = SINGLE_WRITER_LIST.get();
            if (opensTheRound(LIST_TICKETS)) {
                SINGLE_WRITER_LIST.set(plusOne(seen));
            }
        });
    }

    /** The same two calls on an AtomicLong. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicLong_everyThreadGetsThenSets() {
        counted(() -> RACED_LONG.set(RACED_LONG.get() + 1));
    }

    /** The same get and set from one writer a round, with the others only reading. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicLong_oneWriterGetsThenSets() {
        counted(() -> {
            long seen = SINGLE_WRITER_LONG.get();
            if (opensTheRound(LONG_TICKETS)) {
                SINGLE_WRITER_LONG.set(seen + 1);
            }
        });
    }

    /**
     * Registers a callback that joins {@code gate}, completes the source on the shared pool so the
     * callback runs there, and completes {@code gate} either before the source, so the join finds
     * it done, or once the callback has started, so the join waits.
     */
    private static void callbackJoins(boolean gateFirst) throws InterruptedException {
        CompletableFuture<Object> source = new CompletableFuture<>();
        CompletableFuture<Object> gate = new CompletableFuture<>();
        CountDownLatch inCallback = new CountDownLatch(1);
        CompletableFuture<Object> stage = source.thenApply(v -> {
            inCallback.countDown();
            return gate.join();
        });
        if (gateFirst) {
            gate.complete("open");
        }
        SHARED_POOL.execute(() -> source.complete("go"));
        assertTrue(inCallback.await(10, TimeUnit.SECONDS), "the callback did not start");
        if (!gateFirst) {
            Thread.sleep(20); // lets the callback reach the join before the gate opens
            gate.complete("open");
        }
        stage.join();
    }

    /** A callback joins a future the body completes only after the callback has started. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_callbackJoinsAPendingFuture() {
        counted(() -> callbackJoins(false));
    }

    /** The same callback and join, with the joined future completed first. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_callbackJoinsADoneFuture() {
        counted(() -> callbackJoins(true));
    }

    /** A supplier that sleeps briefly: blocking work. */
    private static Object sleepBriefly() {
        try {
            Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "slept";
    }

    /**
     * Every worker hands the common pool a sleeping supplier. The pool is named explicitly: with
     * parallelism 1, which a two-core runner has, the JDK runs an executor-less async task on a
     * thread of its own and no pool worker would ever sleep.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_sleepsOnTheCommonPool() {
        counted(() -> supplySleeping(true));
    }

    /** The same sleeping supplier on a pool of its own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_sleepsOnADedicatedPool() {
        counted(() -> supplySleeping(false));
    }

    /** Hands the sleeping supplier to the common pool or to the shared one, and waits for it. */
    private static void supplySleeping(boolean onTheCommonPool) {
        CompletableFuture.supplyAsync(CorpusAgentPairLaneTest::sleepBriefly,
                onTheCommonPool ? ForkJoinPool.commonPool() : SHARED_POOL).join();
    }

    // --- A swallowed InterruptedException ------------------------------------------------------

    /** Stays empty; the interrupt rows poll it briefly, which is a call that throws InterruptedException. */
    private static final BlockingQueue<Object> INTERRUPT_QUEUE = new ArrayBlockingQueue<>(1);

    /** Polls the hand-over queue briefly; an interrupt is caught, logged by nobody, and lost. */
    private static void pollSwallowingTheInterrupt() {
        try {
            INTERRUPT_QUEUE.poll(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // lost: neither rethrown nor restored
        }
    }

    /** The same poll, restoring the flag when interrupted. */
    private static void pollRestoringTheInterrupt() {
        try {
            INTERRUPT_QUEUE.poll(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Every worker calls a method whose InterruptedException handler neither rethrows nor restores
     * the flag. No interrupt arrives; the handler's code is what the weaver judged.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_interrupt_swallowedByAHandler() {
        counted(CorpusAgentPairLaneTest::pollSwallowingTheInterrupt);
    }

    /** The same poll, through a handler that restores the flag. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_interrupt_restoredByAHandler() {
        counted(CorpusAgentPairLaneTest::pollRestoringTheInterrupt);
    }

    /** Polls, swallowing the interrupt, for the default preset's interrupt detector. */
    private static void takeSwallowingTheInterrupt() {
        try {
            INTERRUPT_QUEUE.poll(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            INTERRUPT_QUEUE.clear();
        }
    }

    /** The same poll, rethrowing the interrupt wrapped. */
    private static void takeRethrowingTheInterrupt() {
        try {
            INTERRUPT_QUEUE.poll(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The same swallowing shape, named for INTERRUPT_MISHANDLING, the default preset's detector. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_interrupt_mishandledByAHandler() {
        counted(CorpusAgentPairLaneTest::takeSwallowingTheInterrupt);
    }

    /** The same poll, through a handler that restores the flag and rethrows. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_interrupt_rethrownByAHandler() {
        counted(CorpusAgentPairLaneTest::takeRethrowingTheInterrupt);
    }

    // --- Iterating a synchronized wrapper --------------------------------------------------------

    private static final java.util.List<Object> SYNCHRONIZED_LIST =
            java.util.Collections.synchronizedList(new java.util.ArrayList<>(java.util.List.of("a", "b")));

    /** Where the walks put what they read, so the loop is not dead code. */
    private static final java.util.concurrent.atomic.LongAdder WALKED =
            new java.util.concurrent.atomic.LongAdder();

    /** Walks the synchronized list, under its monitor or not. */
    private static void walkTheSynchronizedList(boolean underItsMonitor) {
        if (underItsMonitor) {
            synchronized (SYNCHRONIZED_LIST) {
                for (Object element : SYNCHRONIZED_LIST) {
                    WALKED.add(element.hashCode());
                }
            }
            return;
        }
        for (Object element : SYNCHRONIZED_LIST) {
            WALKED.add(element.hashCode());
        }
    }

    /** Every worker iterates a Collections.synchronizedList with no lock held. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_synchronizedList_iteratedWithoutItsLock() {
        counted(() -> walkTheSynchronizedList(false));
    }

    /** The same iteration inside synchronized (list), as the wrapper's javadoc requires. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_synchronizedList_iteratedUnderItsLock() {
        counted(() -> walkTheSynchronizedList(true));
    }

    // --- A system property written from every worker ------------------------------------------

    /** The property the two rows write; cleared when the lane ends. */
    private static final String PROPERTY = "corpus-eval.agent-pair.property";

    /** Sets the property to the worker's name, under the properties table's monitor or not. */
    private static void setTheProperty(boolean underTheTablesMonitor) {
        if (underTheTablesMonitor) {
            synchronized (System.getProperties()) {
                System.setProperty(PROPERTY, Thread.currentThread().getName());
            }
            return;
        }
        System.setProperty(PROPERTY, Thread.currentThread().getName());
    }

    /** Every worker sets one system property with no lock held. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_systemProperty_setByEveryWorker() {
        counted(() -> setTheProperty(false));
    }

    /** The same writes under the properties table's own monitor. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_systemProperty_setUnderTheTablesLock() {
        counted(() -> setTheProperty(true));
    }

    // --- A child process waited for before its output is read -------------------------------

    /** Children the undrained row has started: one per worker, not one per execution. */
    private static final AtomicInteger UNDRAINED_CHILDREN = new AtomicInteger();

    /** Children the drained row has started, capped the same way. */
    private static final AtomicInteger DRAINED_CHILDREN = new AtomicInteger();

    /**
     * Starts {@code java -version} with its output merged into one pipe and waits for it: either
     * reading only once the wait returns, or with a drain thread started first. The first
     * {@link #THREADS} executions of a row start a child and the rest return, because each child
     * is a JVM and the rows judge the wait, not how many there were.
     */
    private static void waitForAChild(boolean drainWhileWaiting, AtomicInteger started)
            throws InterruptedException {
        if (started.incrementAndGet() > THREADS) {
            return;
        }
        String java = ProcessHandle.current().info().command().orElse("java");
        Process child;
        try {
            child = new ProcessBuilder(java, "-version").redirectErrorStream(true).start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            if (drainWhileWaiting) {
                Thread drain = new Thread(() -> readAll(child));
                drain.setDaemon(true);
                drain.start();
                child.waitFor();
                drain.join();
            } else {
                child.waitFor();
                readAll(child);
            }
        } finally {
            child.destroyForcibly();
        }
    }

    private static void readAll(Process child) {
        try {
            child.getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Every worker sleeps on a Netty event-loop-class thread it starts. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_nettyThread_sleepsOnAnEventLoopThread() {
        counted(() -> sleepOnANettyThread(false));
    }

    /** The same sleep on a Netty thread that permits blocking calls. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_nettyThread_sleepsOnAnOrdinaryThread() {
        counted(() -> sleepOnANettyThread(true));
    }

    /** Starts a Netty thread that sleeps 1 ms, permitting blocking calls or not, and joins it. */
    private static void sleepOnANettyThread(boolean permitBlocking) throws InterruptedException {
        Runnable nap = () -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread thread = permitBlocking
                ? new io.netty.util.concurrent.FastThreadLocalThread(nap) {
                    @Override
                    public boolean permitBlockingCalls() {
                        return true;
                    }
                }
                : new io.netty.util.concurrent.FastThreadLocalThread(nap);
        thread.start();
        thread.join();
    }

    /** Every worker enters runBlocking on a Netty event-loop-class thread it starts (#1007). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_nettyThread_runBlockingOnAnEventLoopThread() {
        counted(() -> runBlockingOnANettyThread(false));
    }

    /** The same runBlocking on a Netty thread that permits blocking calls. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_nettyThread_runBlockingOnAnOrdinaryThread() {
        counted(() -> runBlockingOnANettyThread(true));
    }

    /**
     * Starts a Netty thread, permitting blocking calls or not, that enters kotlinx's runBlocking
     * with a block that returns at once, and joins it. Called from Java, runBlockingK is the name
     * kotlinx 1.11 compiles a Kotlin runBlocking call to, so the woven call site is the real one.
     */
    private static void runBlockingOnANettyThread(boolean permitBlocking) throws InterruptedException {
        Runnable bridge = () -> kotlinx.coroutines.BuildersKt.runBlockingK(
                kotlin.coroutines.EmptyCoroutineContext.INSTANCE, (scope, continuation) -> "done");
        Thread thread = permitBlocking
                ? new io.netty.util.concurrent.FastThreadLocalThread(bridge) {
                    @Override
                    public boolean permitBlockingCalls() {
                        return true;
                    }
                }
                : new io.netty.util.concurrent.FastThreadLocalThread(bridge);
        thread.start();
        thread.join();
    }

    /** Every worker's coroutine locks a fresh kotlinx Mutex it already holds (#1007). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_kotlinMutex_lockedAgainByItsHolder() {
        counted(() -> lockAFreshMutexTwice(false));
    }

    /** The same two locks with an unlock between them. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_kotlinMutex_unlockedBetweenLocks() {
        counted(() -> lockAFreshMutexTwice(true));
    }

    /**
     * Inside runBlocking, locks a fresh kotlinx Mutex and locks it again, unlocking in between or
     * not. Called from Java, the block receives its own continuation, so each lock and unlock is
     * the INVOKEINTERFACE a Kotlin call compiles to, and the woven call site is the real one.
     *
     * <p>Without the unlock the second lock suspends on the coroutine that holds the mutex, which
     * in Kotlin never returns. Here the block then releases the outer hold itself, which hands
     * the mutex to the waiting lock and resumes the block, so the round ends instead of timing
     * out; the finding is made when the second lock suspends, before that release.
     */
    private static void lockAFreshMutexTwice(boolean unlockBetween) {
        Object suspended = kotlin.coroutines.intrinsics.IntrinsicsKt.getCOROUTINE_SUSPENDED();
        kotlinx.coroutines.BuildersKt.<kotlin.Unit>runBlockingK(
                kotlin.coroutines.EmptyCoroutineContext.INSTANCE, (scope, continuation) -> {
                    kotlinx.coroutines.sync.Mutex mutex = kotlinx.coroutines.sync.MutexKt.Mutex(false);
                    if (mutex.lock(null, continuation) == suspended) {
                        throw new AssertionError("a fresh mutex was not free");
                    }
                    if (unlockBetween) {
                        mutex.unlock(null);
                    }
                    Object again = mutex.lock(null, continuation);
                    if (unlockBetween != (again != suspended)) {
                        throw new AssertionError("the second lock "
                                + (again == suspended ? "waited" : "did not wait"));
                    }
                    mutex.unlock(null);
                    return unlockBetween ? kotlin.Unit.INSTANCE : again;
                });
    }

    /** The coroutines {@link #launchOnGlobalScope} left waiting, cancelled once the lane is over. */
    private static final Queue<kotlinx.coroutines.Job> GLOBAL_LAUNCHES = new ConcurrentLinkedQueue<>();

    /** Every worker launches a coroutine on GlobalScope that outlives the test (#2193). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_coroutineLaunch_globalScopeOutlivesTheTest() {
        counted(() -> GLOBAL_LAUNCHES.add(launchOnGlobalScope()));
    }

    /** Every worker launches the same coroutine as a child of runBlocking, which waits for it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_coroutineLaunch_childOfRunBlocking() {
        counted(() -> GLOBAL_LAUNCHES.add(launchAsAChildOfRunBlocking()));
    }

    /** {@return the child runBlocking launched, finished by the time runBlocking returns} */
    private static kotlinx.coroutines.Job launchAsAChildOfRunBlocking() {
        return kotlinx.coroutines.BuildersKt.runBlockingK(
                kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
                (scope, continuation) -> kotlinx.coroutines.BuildersKt.launch(scope,
                        kotlin.coroutines.EmptyCoroutineContext.INSTANCE, kotlinx.coroutines.CoroutineStart.DEFAULT,
                        (child, childContinuation) -> kotlin.Unit.INSTANCE));
    }

    /**
     * Launches on GlobalScope, unconfined, a coroutine that waits until it is cancelled: it runs on
     * the caller until it suspends and holds no thread or timer while it waits, so nothing but the
     * coroutine itself outlives the test. The launch is the INVOKESTATIC of {@code launch} a Kotlin
     * {@code GlobalScope.launch(Dispatchers.Unconfined, CoroutineStart.DEFAULT) { awaitCancellation() }}
     * compiles to (javac cannot see the synthetic {@code launch$default} a call with a default
     * argument uses, which the weaver matches too), and the woven call site is the real one.
     */
    @SuppressWarnings({"unchecked", "rawtypes"}) // awaitCancellation takes a Continuation<Nothing>
    private static kotlinx.coroutines.Job launchOnGlobalScope() {
        return kotlinx.coroutines.BuildersKt.launch(kotlinx.coroutines.GlobalScope.INSTANCE,
                kotlinx.coroutines.Dispatchers.getUnconfined(), kotlinx.coroutines.CoroutineStart.DEFAULT,
                (scope, continuation) -> kotlinx.coroutines.DelayKt.awaitCancellation(
                        (kotlin.coroutines.Continuation) continuation));
    }

    /** Every worker's two launches emit into one collector, the second while the first is inside emit (#2194). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_flowEmit_twoLaunchesIntoOneCollector() {
        counted(() -> emitFromTwoLaunches(true));
    }

    /** The same two launches, each emitting into a collector of its own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_flowEmit_oneCollectorPerLaunch() {
        counted(() -> emitFromTwoLaunches(false));
    }

    /**
     * A hand-written FlowCollector whose emit adds to a list and then suspends, as a collector that
     * writes somewhere slow does: a second emitter entering meanwhile runs it concurrently.
     */
    static final class Tally implements kotlinx.coroutines.flow.FlowCollector<Integer> {
        final List<Integer> items = new ArrayList<>();

        @Override
        public Object emit(Integer value, kotlin.coroutines.Continuation<? super kotlin.Unit> continuation) {
            items.add(value);
            return kotlinx.coroutines.DelayKt.delay(20, continuation);
        }
    }

    /**
     * Inside runBlocking, launches two coroutines that each emit one value, into one shared
     * collector or into one each. They take turns on runBlocking's thread, so with one collector the
     * second enters emit while the first is suspended inside it. The emit is the INVOKEINTERFACE of
     * FlowCollector.emit kotlinc compiles a call through the interface to.
     */
    private static void emitFromTwoLaunches(boolean shared) {
        kotlinx.coroutines.BuildersKt.<kotlin.Unit>runBlockingK(
                kotlin.coroutines.EmptyCoroutineContext.INSTANCE, (scope, continuation) -> {
                    kotlinx.coroutines.flow.FlowCollector<Integer> first = new Tally();
                    kotlinx.coroutines.flow.FlowCollector<Integer> second = shared ? first : new Tally();
                    kotlinx.coroutines.BuildersKt.launch(scope, kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
                            kotlinx.coroutines.CoroutineStart.DEFAULT, (child, c) -> first.emit(1, c));
                    kotlinx.coroutines.BuildersKt.launch(scope, kotlin.coroutines.EmptyCoroutineContext.INSTANCE,
                            kotlinx.coroutines.CoroutineStart.DEFAULT, (child, c) -> second.emit(2, c));
                    return kotlin.Unit.INSTANCE;
                });
    }

    /** The senders {@link #sendNobodyReceives} left suspended, cancelled once the lane is over. */
    private static final Queue<kotlinx.coroutines.Job> WAITING_SENDERS = new ConcurrentLinkedQueue<>();

    /** Every worker leaves a coroutine suspended in send on a channel nobody receives from or closes (#2194). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_channelSend_leftWaiting() {
        counted(() -> sendNobodyReceives(false));
    }

    /** The same sender, and the worker cancels the channel once it stops consuming. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_channelSend_channelCancelled() {
        counted(() -> sendNobodyReceives(true));
    }

    /** The platform threads the silent native-call row hands its sleep to: the detector's own remedy. */
    private static final ExecutorService NATIVE_CALLS_OFF_THE_CARRIER = Executors.newFixedThreadPool(THREADS);

    /** Every virtual worker sleeps 20 ms in a JNI call, holding its carrier the whole time (#2195). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jniCall_sleepOnTheVirtualWorker() {
        counted(NativeSleep::sleep20);
    }

    /** The same JNI call, handed to a platform thread while the virtual worker waits for it and parks. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jniCall_sleepOnAPlatformThread() {
        counted(() -> {
            try {
                NATIVE_CALLS_OFF_THE_CARRIER.submit(NativeSleep::sleep20).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        });
    }

    // --- ZipFile close race (#2180) --------------------------------------------------------------

    /** A one-entry zip, written once; every round opens it afresh. */
    private static final Path ZIP_FIXTURE = writeZipFixture();

    /** This round's zip, opened by the barrier action once every worker of the round has arrived. */
    private static volatile ZipFile roundZip;
    private static volatile CountDownLatch roundZipClosed = new CountDownLatch(1);
    private static final AtomicBoolean ROUND_ZIP_CLOSER = new AtomicBoolean();
    private static final CyclicBarrier ZIP_ROUND_START = new CyclicBarrier(THREADS, CorpusAgentPairLaneTest::openRoundZip);
    private static final CyclicBarrier ZIP_READS_DONE = new CyclicBarrier(THREADS);

    private static Path writeZipFixture() {
        try {
            Path file = java.nio.file.Files.createTempFile("corpus-zip", ".zip");
            file.toFile().deleteOnExit();
            try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(file);
                 ZipOutputStream zip = new ZipOutputStream(out)) {
                zip.putNextEntry(new ZipEntry("a.txt"));
                zip.write('a');
                zip.closeEntry();
            }
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void openRoundZip() {
        try {
            roundZip = new ZipFile(ZIP_FIXTURE.toFile());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        roundZipClosed = new CountDownLatch(1);
        ROUND_ZIP_CLOSER.set(false);
    }

    private static void awaitZip(CyclicBarrier gate) {
        try {
            gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * One worker of each round closes the round's shared zip, and the others read it once the close
     * has returned. The JDK refuses the read ("zip file closed"); nothing told the readers the zip
     * was gone. Nothing is recorded: the woven getEntry and close() are the feed.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_zipFile_readAfterAnotherWorkerClosedIt() throws Exception {
        awaitZip(ZIP_ROUND_START);
        ZipFile zip = roundZip;
        if (ROUND_ZIP_CLOSER.compareAndSet(false, true)) {
            zip.close();
            roundZipClosed.countDown();
            return;
        }
        if (!roundZipClosed.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the round's closer never closed");
        }
        try {
            zip.getEntry("a.txt");
        } catch (IllegalStateException closed) {
            // what the race costs a real reader
        }
    }

    /**
     * Every worker reads the round's zip and all reads end at a barrier; then one worker claims the
     * close, as in the bug, and the others close it again once it has. A ZipFile's close is
     * idempotent, so the closes after the first tear nothing down, and no read follows any of them.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_zipFile_everyReadEndsBeforeAnyClose() throws Exception {
        awaitZip(ZIP_ROUND_START);
        ZipFile zip = roundZip;
        assertTrue(zip.getEntry("a.txt") != null, "fixture entry missing");
        awaitZip(ZIP_READS_DONE);
        if (ROUND_ZIP_CLOSER.compareAndSet(false, true)) {
            zip.close();
            roundZipClosed.countDown();
            return;
        }
        if (!roundZipClosed.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the round's closer never closed");
        }
        zip.close();
    }

    // --- A lock used through its monitor (#2231) ------------------------------------------------

    private static final ReentrantLock MONITORED_LOCK = new ReentrantLock();
    private static final ReentrantLock LOCK_BESIDE_A_MONITOR = new ReentrantLock();
    private static final Object MONITOR_BESIDE_A_LOCK = new Object();
    private static final AtomicInteger MONITOR_PAIR_COUNT = new AtomicInteger();

    /** synchronized (lock) and lock.lock() on one ReentrantLock: the two exclude nobody. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_monitor_onALockAlsoLocked() {
        synchronized (MONITORED_LOCK) {
            MONITOR_PAIR_COUNT.incrementAndGet();
        }
        MONITORED_LOCK.lock();
        try {
            MONITOR_PAIR_COUNT.incrementAndGet();
        } finally {
            MONITORED_LOCK.unlock();
        }
    }

    /** The same two regions, with a plain object as the monitor. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_monitor_onAnObjectBesideTheLock() {
        synchronized (MONITOR_BESIDE_A_LOCK) {
            MONITOR_PAIR_COUNT.incrementAndGet();
        }
        LOCK_BESIDE_A_MONITOR.lock();
        try {
            MONITOR_PAIR_COUNT.incrementAndGet();
        } finally {
            LOCK_BESIDE_A_MONITOR.unlock();
        }
    }

    // --- DiscardedTaskFuture (#2232) ------------------------------------------------------------

    /**
     * Gives a discarding pool of one thread and {@code slots} queue slots three tasks, waits briefly
     * for the third, then lets the pool finish.
     */
    private static void submitAThirdTask(int slots) throws Exception {
        java.util.concurrent.CountDownLatch running = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(slots),
                new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
        try {
            pool.execute(() -> {
                running.countDown();
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            running.await();
            pool.execute(() -> { });
            java.util.concurrent.Future<String> third = pool.submit(() -> "third");
            try {
                third.get(10, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                // what a caller with no timeout would wait for, for ever
            }
        } finally {
            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** The pool drops the third task and its future never completes. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_submit_aFullPoolDiscards() throws Exception {
        submitAThirdTask(1);
    }

    /** The third task has a slot, so it runs after the caller gave up waiting. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_submit_aPoolWithRoomQueues() throws Exception {
        submitAThirdTask(2);
    }

    // --- SharedServiceLoader (#2235) ------------------------------------------------------------

    private static final java.util.ServiceLoader<java.nio.file.spi.FileSystemProvider> SHARED_LOADER =
            java.util.ServiceLoader.load(java.nio.file.spi.FileSystemProvider.class);

    private static void firstProvider(java.util.ServiceLoader<java.nio.file.spi.FileSystemProvider> loader) {
        try {
            loader.findFirst();
        } catch (RuntimeException | java.util.ServiceConfigurationError raced) {
            // what the race costs a real caller
        }
    }

    /** One loader, asked by every thread. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_serviceLoader_sharedByEveryThread() {
        firstProvider(SHARED_LOADER);
    }

    /** A loader of the body's own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_serviceLoader_onePerThread() {
        firstProvider(java.util.ServiceLoader.load(java.nio.file.spi.FileSystemProvider.class));
    }

    // --- UnreachableMaxPoolSize (#2234) ---------------------------------------------------------

    /** Gives a pool of 1 to 4 threads three tasks that hold their threads, then lets it finish. */
    private static void loadAGrowingPool(java.util.concurrent.BlockingQueue<Runnable> queue) throws Exception {
        java.util.concurrent.CountDownLatch running = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(1, 4, 1,
                java.util.concurrent.TimeUnit.SECONDS, queue);
        Runnable task = () -> {
            running.countDown();
            try {
                gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            pool.execute(task);
            running.await();
            for (int i = 0; i < 2; i++) {
                pool.execute(task);
            }
        } finally {
            gate.countDown();
            pool.shutdown();
            pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** Two tasks wait, and the pool stays at one thread. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_pool_unboundedQueueKeepsItAtCoreSize() throws Exception {
        loadAGrowingPool(new java.util.concurrent.LinkedBlockingQueue<>());
    }

    /** One task waits, and the third starts a thread. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_pool_boundedQueueLetsItGrow() throws Exception {
        loadAGrowingPool(new java.util.concurrent.ArrayBlockingQueue<>(1));
    }

    // --- BlockingCleanerAction (#2233) ----------------------------------------------------------

    /** Set by the one body that waits for a collection; one finding needs one, and each costs a full GC. */
    private static final java.util.concurrent.atomic.AtomicBoolean COLLECTED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static java.lang.ref.Cleaner.Cleanable registerASleepyAction(java.util.concurrent.CountDownLatch ran) {
        return java.lang.ref.Cleaner.create().register(new Object(), () -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ran.countDown();
        });
    }

    private static void dropAndCollect() throws InterruptedException {
        java.util.concurrent.CountDownLatch ran = new java.util.concurrent.CountDownLatch(1);
        registerASleepyAction(ran);
        if (COLLECTED.compareAndSet(false, true)) {
            for (int i = 0; i < 500 && ran.getCount() > 0; i++) {
                System.gc();
                ran.await(20, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    /** The object is dropped, and the Cleaner runs its action. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_cleaner_actionSleepsOnItsThread() throws Exception {
        dropAndCollect();
    }

    /** The caller runs the same action itself. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_cleaner_actionSleepsOnTheCaller() throws Exception {
        registerASleepyAction(new java.util.concurrent.CountDownLatch(1)).clean();
    }

    // --- ConcurrentMapBlockingCompute (#2325) ---------------------------------------------------

    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> LOADED_IN_THE_MAP =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> LOADED_BEFORE =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static int slowLoad() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 1;
    }

    /** The one load of the key runs with its bin locked. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_concurrentHashMap_functionSleeps() {
        LOADED_IN_THE_MAP.computeIfAbsent("rate", key -> slowLoad());
    }

    /** The load is over before the map is asked. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_concurrentHashMap_sleepsBeforeTheCall() {
        if (!LOADED_BEFORE.containsKey("rate")) {
            int loaded = slowLoad();
            LOADED_BEFORE.computeIfAbsent("rate", key -> loaded);
        }
        LOADED_BEFORE.computeIfPresent("rate", (key, value) -> value);
    }

    // --- CompletableFutureCompleteUnderLock (#2327) ---------------------------------------------

    private static final Object DESK = new Object();
    private static final java.util.concurrent.locks.ReentrantLock AUDIT = new java.util.concurrent.locks.ReentrantLock();
    private static int confirmed;
    private static int audited;

    private static java.util.concurrent.CompletableFuture<String> auditedConfirmation() {
        var confirmation = new java.util.concurrent.CompletableFuture<String>();
        confirmation.thenAccept(order -> {
            AUDIT.lock();
            try {
                audited++;
            } finally {
                AUDIT.unlock();
            }
        });
        return confirmation;
    }

    /** The audit runs with both locks held. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_completedUnderTheLock() {
        var confirmation = auditedConfirmation();
        synchronized (DESK) {
            confirmed++;
            confirmation.complete("ok");
        }
    }

    /** The audit runs with its own lock held. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_completableFuture_completedAfterTheLock() {
        var confirmation = auditedConfirmation();
        synchronized (DESK) {
            confirmed++;
        }
        confirmation.complete("ok");
    }

    // --- UnmodifiableViewBackingMutation (#2323) ------------------------------------------------

    private static final List<String> SHELF = new ArrayList<>(List.of("tea"));
    private static final List<String> LISTED = java.util.Collections.unmodifiableList(SHELF);
    private static final List<String> LOCKED_SHELF = new ArrayList<>(List.of("tea"));
    private static final List<String> LISTED_LOCKED = java.util.Collections.unmodifiableList(LOCKED_SHELF);

    /** The view shows the element another worker is replacing. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_unmodifiableList_readWhileItsListChanges() {
        SHELF.set(0, "milk");
        java.util.Objects.requireNonNull(LISTED.get(0));
    }

    /** The same, one worker at a time. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_unmodifiableList_readUnderTheListsLock() {
        synchronized (LOCKED_SHELF) {
            LOCKED_SHELF.set(0, "milk");
            java.util.Objects.requireNonNull(LISTED_LOCKED.get(0));
        }
    }

    // --- ThreadContextClassLoaderLeak (#2326) ---------------------------------------------------

    private static final ClassLoader PLUGIN =
            new java.net.URLClassLoader("reports", new java.net.URL[0], CorpusAgentPairLaneTest.class.getClassLoader());

    /** The pool thread goes on with the plugin's class loader. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_contextClassLoader_leftOnAPoolThread() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            pool.submit(() -> Thread.currentThread().setContextClassLoader(PLUGIN)).get();
        }
    }

    /** The pool thread goes on as it was. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_contextClassLoader_putBackByTheTask() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(1)) {
            pool.submit(() -> {
                Thread thread = Thread.currentThread();
                ClassLoader before = thread.getContextClassLoader();
                thread.setContextClassLoader(PLUGIN);
                try {
                    return PLUGIN.getName();
                } finally {
                    thread.setContextClassLoader(before);
                }
            }).get();
        }
    }

    // --- CleanerSelfReferenceLeak (#2324) -------------------------------------------------------

    private static final java.lang.ref.Cleaner HANDLES = java.lang.ref.Cleaner.create();

    /** An object with a handle to free. */
    private static final class Handle {
        private final java.util.concurrent.atomic.AtomicInteger open = new java.util.concurrent.atomic.AtomicInteger(1);

        void free() {
            open.set(0);
        }
    }

    /** The Cleaner keeps the method reference, and the method reference keeps the handle. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true)
    void agent_cleanerAction_holdsItsObject() {
        Handle handle = new Handle();
        HANDLES.register(handle, handle::free);
    }

    /** The Cleaner keeps the counter, and the handle can go. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true)
    void agent_cleanerAction_holdsOnlyTheHandle() {
        Handle handle = new Handle();
        java.util.concurrent.atomic.AtomicInteger open = handle.open;
        HANDLES.register(handle, () -> open.set(0));
    }

    // --- SharedSslEngine (#2328) ----------------------------------------------------------------

    private static final javax.net.ssl.SSLEngine LOOSE_ENGINE = tlsClient();
    private static final javax.net.ssl.SSLEngine LOCKED_ENGINE = tlsClient();
    private static final java.util.Queue<java.nio.ByteBuffer> RECORDS = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** An engine that has met no peer: its first record begins the handshake. */
    private static javax.net.ssl.SSLEngine tlsClient() {
        try {
            var engine = javax.net.ssl.SSLContext.getDefault().createSSLEngine();
            engine.setUseClientMode(true);
            return engine;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static java.nio.ByteBuffer wrapped(javax.net.ssl.SSLEngine engine) throws javax.net.ssl.SSLException {
        java.nio.ByteBuffer record = java.nio.ByteBuffer.allocate(20_000);
        engine.wrap(java.nio.ByteBuffer.allocate(0), record);
        return record.flip();
    }

    /** The records reach the queue in either order. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true)
    void agent_sslEngine_wrapsOnManyThreads() throws Exception {
        RECORDS.add(wrapped(LOOSE_ENGINE));
    }

    /** One lock from the call to the queue. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true)
    void agent_sslEngine_wrapsUnderALock() throws Exception {
        synchronized (LOCKED_ENGINE) {
            RECORDS.add(wrapped(LOCKED_ENGINE));
        }
    }

    // --- LockSupportMisuse (#2331) --------------------------------------------------------------

    private static final java.util.concurrent.locks.ReentrantLock PARKED_WITH = new java.util.concurrent.locks.ReentrantLock();
    private static final java.util.concurrent.locks.ReentrantLock PARKED_AFTER = new java.util.concurrent.locks.ReentrantLock();

    /** The lock stays taken while the thread is parked. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lockSupport_parkedWithALock() {
        PARKED_WITH.lock();
        try {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000);
        } finally {
            PARKED_WITH.unlock();
        }
    }

    /** The lock is free by then. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lockSupport_parkedAfterReleasing() {
        PARKED_AFTER.lock();
        PARKED_AFTER.unlock();
        java.util.concurrent.locks.LockSupport.parkNanos(1_000);
    }

    // --- AtomicReferenceValueIdentityCas (#2332) ------------------------------------------------

    private static final java.util.concurrent.atomic.AtomicReference<Integer> SWAPPED_BY_VALUE =
            new java.util.concurrent.atomic.AtomicReference<>(1000);
    private static final java.util.concurrent.atomic.AtomicReference<Integer> SWAPPED_BY_OBJECT =
            new java.util.concurrent.atomic.AtomicReference<>(1000);

    /** The number is there, in another box. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicReference_swapExpectsANewBox() {
        int expected = SWAPPED_BY_VALUE.get();
        SWAPPED_BY_VALUE.compareAndSet(expected, 1000);
    }

    /** The object that was read, until the swap wins. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_atomicReference_swapExpectsWhatItRead() {
        Integer expected;
        do {
            expected = SWAPPED_BY_OBJECT.get();
        } while (!SWAPPED_BY_OBJECT.compareAndSet(expected, expected.intValue()));
    }

    // --- NonParallelCapableClassLoader (#2329) --------------------------------------------------

    /** Finds what its parent finds, one class at a time. */
    private static final class LocksItself extends ClassLoader {
        LocksItself() {
            super(LocksItself.class.getClassLoader());
        }
    }

    /** The same, with a lock for each name. */
    private static final class LocksTheName extends ClassLoader {
        static {
            ClassLoader.registerAsParallelCapable();
        }

        LocksTheName() {
            super(LocksTheName.class.getClassLoader());
        }
    }

    private static final ClassLoader LOCKS_ITSELF = new LocksItself();
    private static final ClassLoader LOCKS_THE_NAME = new LocksTheName();

    /** The loads wait for each other. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_classLoader_sharedAndNotRegistered() throws ClassNotFoundException {
        LOCKS_ITSELF.loadClass("java.util.ArrayList");
    }

    /** They do not. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_classLoader_sharedAndRegistered() throws ClassNotFoundException {
        LOCKS_THE_NAME.loadClass("java.util.ArrayList");
    }

    // --- ShutdownHookMisuse (#2330) -------------------------------------------------------------

    /** They stay until this JVM ends, and do nothing then. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_shutdownHook_leftRegistered() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { }));
    }

    /** One comes and goes with each body. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_shutdownHook_removedAgain() {
        Thread hook = new Thread(() -> { });
        Runtime.getRuntime().addShutdownHook(hook);
        Runtime.getRuntime().removeShutdownHook(hook);
    }

    // --- FileCheckThenAct (#2034) ---------------------------------------------------------------

    /** Two threads each write one file if they find it missing: in step, or one after the other. */
    private static void writeIfMissing(boolean underOneLock) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("corpus");
        java.nio.file.Path file = dir.resolve("model.bin");
        java.util.concurrent.CyclicBarrier bothChecked = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        Runnable body = () -> {
            if (underOneLock) {
                lock.lock();
            }
            try {
                if (!java.nio.file.Files.exists(file)) {
                    if (!underOneLock) {
                        bothChecked.await();
                    }
                    java.nio.file.Files.write(file, new byte[8]);
                }
            } catch (java.io.IOException | java.util.concurrent.BrokenBarrierException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                if (underOneLock) {
                    lock.unlock();
                }
            }
        };
        Thread one = new Thread(body);
        Thread two = new Thread(body);
        one.start();
        two.start();
        one.join();
        two.join();
        java.nio.file.Files.delete(file);
        java.nio.file.Files.delete(dir);
    }

    /** Both find no file, and both write it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_files_bothThreadsWriteTheMissingFile() throws Exception {
        writeIfMissing(false);
    }

    /** One writes it, and the other finds it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_files_oneLockOverCheckAndWrite() throws Exception {
        writeIfMissing(true);
    }

    // --- commons-pool2 use after return (#2183) -------------------------------------------------

    /** A pooled connection whose state is a plain field, read and written by woven field instructions. */
    static final class PooledConn {
        int rows;
    }

    /**
     * Resets each connection as it comes back, on the returning thread, as a real factory does (#2141),
     * and again as it goes out, on the borrowing thread inside borrowObject (#2208).
     */
    static final class PooledConnFactory
            extends org.apache.commons.pool2.BasePooledObjectFactory<PooledConn> {
        @Override
        public PooledConn create() {
            return new PooledConn();
        }

        @Override
        public org.apache.commons.pool2.PooledObject<PooledConn> wrap(PooledConn conn) {
            return new org.apache.commons.pool2.impl.DefaultPooledObject<>(conn);
        }

        @Override
        public void passivateObject(org.apache.commons.pool2.PooledObject<PooledConn> pooled) {
            pooled.getObject().rows = 0;
        }

        @Override
        public void activateObject(org.apache.commons.pool2.PooledObject<PooledConn> pooled) {
            pooled.getObject().rows = 0;
        }
    }

    private static final org.apache.commons.pool2.impl.GenericObjectPool<PooledConn> CONN_POOL = connPool();

    private static org.apache.commons.pool2.impl.GenericObjectPool<PooledConn> connPool() {
        var pool = new org.apache.commons.pool2.impl.GenericObjectPool<>(new PooledConnFactory());
        pool.setMaxTotal(THREADS);
        return pool;
    }

    /**
     * Each worker borrows a connection, writes it, returns it and then reads it: the read lands on a
     * connection that is idle again, or already another worker's. Nothing is recorded: the woven
     * borrowObject, returnObject and field read are the feed.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_genericObjectPool_readAfterReturn() throws Exception {
        PooledConn conn = CONN_POOL.borrowObject();
        conn.rows = 7;
        CONN_POOL.returnObject(conn);
        if (conn.rows < 0) {
            throw new IllegalStateException("unreachable: keeps the read");
        }
    }

    /**
     * The same borrow, write and return, with the read before the return. The factory still
     * writes the connection inside returnObject on the returning thread and inside borrowObject on
     * the borrowing one; those writes are the pool's.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_genericObjectPool_readBeforeReturn() throws Exception {
        PooledConn conn = CONN_POOL.borrowObject();
        conn.rows = 7;
        if (conn.rows < 0) {
            throw new IllegalStateException("unreachable: keeps the read");
        }
        CONN_POOL.returnObject(conn);
    }

    /**
     * A 20 ms sleep in the kernel through a JNI call: JNA direct mapping binds this class's own
     * {@code static native} methods to the C library's {@code usleep}, or to kernel32's
     * {@code Sleep} on Windows, so the call in {@link #sleep20} is the {@code INVOKESTATIC} of a
     * native method of the woven class that {@code NativeCallWeaver} rewrites.
     */
    static final class NativeSleep {
        private static final boolean WINDOWS = com.sun.jna.Platform.isWindows();

        static {
            com.sun.jna.Native.register(WINDOWS ? WindowsSleep.class : PosixSleep.class,
                    WINDOWS ? "kernel32" : com.sun.jna.Platform.C_LIBRARY_NAME);
        }

        private NativeSleep() {
        }

        static void sleep20() {
            if (WINDOWS) {
                WindowsSleep.sleep(20);
            } else {
                PosixSleep.sleep(20);
            }
        }
    }

    /** kernel32's {@code Sleep}, bound by {@link NativeSleep}. */
    static final class WindowsSleep {
        private WindowsSleep() {
        }

        @SuppressWarnings("MethodName") // the C function's own name: direct mapping binds by it
        static native void Sleep(int milliseconds);

        static void sleep(int milliseconds) {
            Sleep(milliseconds);
        }
    }

    /** The C library's {@code usleep}, bound by {@link NativeSleep}. */
    static final class PosixSleep {
        private PosixSleep() {
        }

        static native int usleep(int microseconds);

        static void sleep(int milliseconds) {
            usleep(milliseconds * 1000);
        }
    }

    /**
     * Launches, unconfined, a coroutine that sends on a fresh rendezvous channel: it runs on the
     * worker until the send suspends, since nobody receives. With {@code cancel} the worker then
     * cancels the channel, which resumes the sender with a CancellationException.
     */
    private static void sendNobodyReceives(boolean cancel) {
        kotlinx.coroutines.channels.Channel<Integer> channel = kotlinx.coroutines.channels.ChannelKt.Channel(
                0, kotlinx.coroutines.channels.BufferOverflow.SUSPEND, null);
        WAITING_SENDERS.add(kotlinx.coroutines.BuildersKt.launch(kotlinx.coroutines.GlobalScope.INSTANCE,
                kotlinx.coroutines.Dispatchers.getUnconfined(), kotlinx.coroutines.CoroutineStart.DEFAULT,
                (scope, continuation) -> channel.send(1, continuation)));
        if (cancel) {
            channel.cancel((java.util.concurrent.CancellationException) null);
        }
    }

    /** Every worker's coroutine cancels itself, catches the cancellation and returns (#2192). */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_coroutineCancel_caughtAndReturned() {
        counted(() -> catchOwnCancellation(false));
    }

    /** The same catch, rethrowing what it caught. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_coroutineCancel_caughtAndRethrown() {
        counted(() -> catchOwnCancellation(true));
    }

    /**
     * Inside runBlocking, cancels the coroutine's own Job, catches the CancellationException
     * ensureActive() then throws, and returns or rethrows it. Called from Java, the block is a
     * method whose last parameter is the continuation, the shape of a suspend function, so its
     * handler is woven like kotlinc's, and the coroutine step that runs it is kotlin stdlib's own.
     * runBlocking reports the cancelled coroutine either way.
     */
    private static void catchOwnCancellation(boolean rethrow) {
        try {
            kotlinx.coroutines.BuildersKt.<kotlin.Unit>runBlockingK(
                    kotlin.coroutines.EmptyCoroutineContext.INSTANCE, (scope, continuation) -> {
                        kotlinx.coroutines.Job job = scope.getCoroutineContext().get(kotlinx.coroutines.Job.Key);
                        if (job == null) {
                            throw new AssertionError("runBlocking's coroutine has no Job");
                        }
                        job.cancel((java.util.concurrent.CancellationException) null);
                        try {
                            kotlinx.coroutines.JobKt.ensureActive(job);
                        } catch (java.util.concurrent.CancellationException cancelled) {
                            if (rethrow) {
                                throw cancelled;
                            }
                        }
                        return kotlin.Unit.INSTANCE;
                    });
        } catch (java.util.concurrent.CancellationException expected) {
            // The coroutine was cancelled; runBlocking says so whether its block returned or threw.
        }
    }

    /** Every worker writes one byte into a fresh pipe and reads it back on the same thread. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_pipe_bothEndsOnOneThread() {
        counted(() -> {
            try {
                java.io.PipedInputStream in = new java.io.PipedInputStream();
                java.io.PipedOutputStream out = new java.io.PipedOutputStream(in);
                Thread writer = Thread.currentThread();
                out.write(writer.getName().length());
                out.close();
                in.read();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** The same byte through the same pipe, written by a thread of its own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_pipe_oneThreadPerEnd() {
        counted(() -> {
            try {
                java.io.PipedInputStream in = new java.io.PipedInputStream();
                java.io.PipedOutputStream out = new java.io.PipedOutputStream(in);
                Thread writer = new Thread(() -> {
                    try {
                        out.write(Thread.currentThread().getName().length());
                        out.close();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                writer.start();
                in.read();
                writer.join();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    /** Every worker waits for its child before anything reads the child's output. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 60_000, detectAll = true)
    void agent_process_waitedForBeforeDraining() {
        counted(() -> waitForAChild(false, UNDRAINED_CHILDREN));
    }

    /** The same child, drained by a thread started before the wait. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 60_000, detectAll = true)
    void agent_process_drainedWhileWaiting() {
        counted(() -> waitForAChild(true, DRAINED_CHILDREN));
    }

    // --- Thread daemon flag, left running (#736) ----------------------------------------------

    /**
     * Released when the lane ends, which is after every row's analysis: whatever the daemon-hygiene
     * rows leave running is still alive when its row is judged, and gone before the JVM exits.
     */
    private static final CountDownLatch LANE_OVER = new CountDownLatch(1);

    private static final AtomicBoolean UNDECIDED_THREAD_STARTED = new AtomicBoolean();

    private static final AtomicBoolean DAEMON_THREAD_STARTED = new AtomicBoolean();

    /** What a worker thread left running does: waits, bounded, for the lane to end. */
    private static void runUntilTheLaneEnds() {
        try {
            LANE_OVER.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Starts a worker thread and leaves it running, with no daemon decision.
     *
     * <p>One execution of the run starts it; the rest only count. The worker is daemon here, by
     * inheritance from the runner's daemon worker, which is exactly what makes the missing
     * decision invisible to {@code isDaemon()}: started from {@code main}, the same code keeps the
     * JVM from exiting. The woven {@code new Thread} and {@code start} are the detector's only
     * input.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_thread_startedWithNoDaemonDecision() {
        counted(() -> {
            if (UNDECIDED_THREAD_STARTED.compareAndSet(false, true)) {
                Thread worker = new Thread(CorpusAgentPairLaneTest::runUntilTheLaneEnds,
                        "corpus-undecided-worker");
                worker.start();
            }
        });
    }

    /** The same worker, marked daemon before it starts, which is the fix. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_thread_markedDaemonBeforeStart() {
        counted(() -> {
            if (DAEMON_THREAD_STARTED.compareAndSet(false, true)) {
                Thread worker = new Thread(CorpusAgentPairLaneTest::runUntilTheLaneEnds,
                        "corpus-daemon-worker");
                worker.setDaemon(true);
                worker.start();
            }
        });
    }

    // --- Guava service, left running (#736) ---------------------------------------------------

    /**
     * A Guava service whose {@code run} lasts until it is stopped, bounded by the lane's end.
     *
     * <p>{@code AbstractExecutionThreadService}'s default executor starts {@code run} on a thread
     * from {@code MoreExecutors.newThread}, which comes from {@code Executors.defaultThreadFactory}
     * and is therefore never daemon, and the {@code Thread.start} is in Guava's bytecode.
     */
    private static final class LingeringService extends AbstractExecutionThreadService {

        private final CountDownLatch stopped = new CountDownLatch(1);

        @Override
        protected void run() throws InterruptedException {
            stopped.await(60, TimeUnit.SECONDS);
        }

        @Override
        protected void triggerShutdown() {
            stopped.countDown();
        }
    }

    private static final LingeringService SERVICE_LEFT_RUNNING = new LingeringService();

    private static final LingeringService SERVICE_STOPPED = new LingeringService();

    private static final AtomicBoolean SERVICE_LEFT_RUNNING_STARTED = new AtomicBoolean();

    private static final AtomicBoolean SERVICE_STOPPED_STARTED = new AtomicBoolean();

    /**
     * Starts a Guava service and leaves it running past the end of the run.
     *
     * <p>Its thread is non-daemon, so a program that does this never exits. Nothing is recorded:
     * the woven {@code Thread.start} inside Guava is the detector's only input.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaService_startedAndLeftRunning() {
        counted(() -> {
            if (SERVICE_LEFT_RUNNING_STARTED.compareAndSet(false, true)) {
                SERVICE_LEFT_RUNNING.startAsync().awaitRunning();
            }
        });
    }

    /** The same service, stopped and awaited before the run ends, which is the fix. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaService_stoppedBeforeTheRunEnds() {
        counted(() -> {
            if (SERVICE_STOPPED_STARTED.compareAndSet(false, true)) {
                SERVICE_STOPPED.startAsync().awaitRunning();
                SERVICE_STOPPED.stopAsync().awaitTerminated();
            }
        });
    }

    private static final LingeringService LEAKING_SERVICE = new LingeringService();

    private static final LingeringService ENDING_SERVICE = new LingeringService();

    private static final AtomicBoolean LEAKING_SERVICE_STARTED = new AtomicBoolean();

    private static final AtomicBoolean ENDING_SERVICE_STARTED = new AtomicBoolean();

    /**
     * Starts a Guava service and never stops it, so its thread outlives the run (#1056).
     *
     * <p>Nothing is recorded: Guava's own {@code Thread.start} is the woven call that tells
     * {@code ThreadLeakDetector} the thread exists, and the detector finds it alive at analysis.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaService_leavesItsThreadAlive() {
        counted(() -> {
            if (LEAKING_SERVICE_STARTED.compareAndSet(false, true)) {
                LEAKING_SERVICE.startAsync().awaitRunning();
            }
        });
    }

    /** The same service, stopped and awaited before the run ends, so its thread has ended. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaService_stoppedSoItsThreadEnds() {
        counted(() -> {
            if (ENDING_SERVICE_STARTED.compareAndSet(false, true)) {
                ENDING_SERVICE.startAsync().awaitRunning();
                ENDING_SERVICE.stopAsync().awaitTerminated();
            }
        });
    }

    /**
     * Sleeps with a StampedLock write stamp held.
     *
     * <p>A StampedLock keeps no owner, so neither {@code Thread.holdsLock} nor an owner query can
     * say this thread holds it. The detector confirms it from the thread's own lockset entry,
     * which the woven {@code writeLock} put there, and from the lock being write-locked (#543).
     * Before that, the sleep was dropped whatever the lock's state.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sleepStamped_whileHoldingTheWriteStamp() {
        counted(() -> {
            StampedLock lock = new StampedLock();
            long stamp = lock.writeLock();
            try {
                Thread.sleep(1);
            } finally {
                lock.unlockWrite(stamp);
            }
        });
    }

    /** The same stamp taken and released, and the same sleep after it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_sleepStamped_afterReleasingTheWriteStamp() {
        counted(() -> {
            StampedLock lock = new StampedLock();
            long stamp = lock.writeLock();
            try {
                Thread.onSpinWait();
            } finally {
                lock.unlockWrite(stamp);
            }
            Thread.sleep(1);
        });
    }

    // --- Lock order --------------------------------------------------------------------------

    /**
     * Nests the two locks one way and then the other.
     *
     * <p>Every worker runs the body, so each order is taken by several threads, and a nesting by
     * one thread and its reverse by another, under no common lock, is the inversion (#1242: one
     * thread taking both orders cannot deadlock with itself). {@code ORDER_GUARD} keeps the
     * workers out of the region one at a time, so that writing the inversion does not mean
     * suffering it, and is a semaphore so that it is not itself a common lock.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lockOrder_nestedBothWays() {
        counted(() -> {
            orderSerialised(() -> {
                LOCK_A.lock();
                try {
                    LOCK_B.lock();
                    LOCK_B.unlock();
                } finally {
                    LOCK_A.unlock();
                }
                LOCK_B.lock();
                try {
                    LOCK_A.lock();
                    LOCK_A.unlock();
                } finally {
                    LOCK_B.unlock();
                }
            });
        });
    }

    /** The same two locks, always A before B, which is the consistent global order. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lockOrder_nestedOneWay() {
        counted(() -> {
            orderSerialised(() -> {
                LOCK_A.lock();
                try {
                    LOCK_B.lock();
                    LOCK_B.unlock();
                } finally {
                    LOCK_A.unlock();
                }
                LOCK_A.lock();
                try {
                    LOCK_B.lock();
                    LOCK_B.unlock();
                } finally {
                    LOCK_A.unlock();
                }
            });
        });
    }

    /**
     * Nests the two monitors one way and then the other, the ReentrantLock row written with
     * {@code synchronized}. Serialised like it, by a semaphore, which is no lock (#1243).
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_monitorOrder_nestedBothWays() {
        counted(() -> orderSerialised(() -> {
            synchronized (MONITOR_ORDER_A) {
                synchronized (MONITOR_ORDER_B) {
                    monitorOrderWork++;
                }
            }
            synchronized (MONITOR_ORDER_B) {
                synchronized (MONITOR_ORDER_A) {
                    monitorOrderWork++;
                }
            }
        }));
    }

    /** The same two monitors, always A before B. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_monitorOrder_nestedOneWay() {
        counted(() -> orderSerialised(() -> {
            synchronized (MONITOR_ORDER_A) {
                synchronized (MONITOR_ORDER_B) {
                    monitorOrderWork++;
                }
            }
        }));
    }

    // --- Lock leaks --------------------------------------------------------------------------

    /**
     * Acquires a lock and returns without releasing it.
     *
     * <p>A fresh lock per body execution, so the leak cannot block another worker. What the
     * detector sees is still an acquire with no matching release, and a lock still held when the
     * run is analysed.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lock_acquiredAndNeverReleased() {
        counted(() -> {
            ReentrantLock leaked = new ReentrantLock();
            leaked.lock();
        });
    }

    /** The shape the ReentrantLock javadoc's own example shows. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lock_releasedInFinally() {
        counted(() -> {
            ReentrantLock balanced = new ReentrantLock();
            balanced.lock();
            try {
                Thread.onSpinWait();
            } finally {
                balanced.unlock();
            }
        });
    }

    // --- tryLock -----------------------------------------------------------------------------

    /**
     * Unlocks after a tryLock that returned false.
     *
     * <p>Forcing the failure without another thread is what makes this structural. StampedLock is
     * not reentrant, so a write lock the calling thread already holds refuses its own
     * {@code tryLock} on every attempt, whoever else is running. The {@code unlock} then releases
     * the lock the earlier {@code lock()} took, which is exactly the bug: the code believes the
     * tryLock handed it something.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_tryLock_unlockedAfterFailing() {
        counted(() -> {
            Lock write = new StampedLock().asWriteLock();
            write.lock();
            write.tryLock();
            write.unlock();
        });
    }

    /**
     * The same call sites with the unlock inside the branch the tryLock guards.
     *
     * <p>It takes and releases the lock first so that both halves of the pair go through
     * {@code lock} as well as {@code tryLock} and {@code unlock}. The detector keys on the
     * thread's last recorded outcome for a lock, so a row that skipped the plain acquisition
     * would be skipping the shape most likely to be misjudged.
     */
    /**
     * A read-through cache that upgrades under the read lock: it reads, misses, and tries for the
     * write lock while still reading (#1255).
     *
     * <p>Structural, like the StampedLock rows: the lock is the body's own, so no other thread is
     * involved, and the try fails only because {@code ReentrantReadWriteLock} never grants the
     * write lock to a reader. The fill never runs, in any round.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_readWriteLock_upgradedUnderRead() {
        counted(() -> {
            ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
            Map<String, String> cache = new HashMap<>();
            rw.readLock().lock();
            try {
                if (cache.get("k") == null && rw.writeLock().tryLock()) {
                    try {
                        cache.put("k", "v");
                    } finally {
                        rw.writeLock().unlock();
                    }
                }
            } finally {
                rw.readLock().unlock();
            }
        });
    }

    /**
     * The same cache with the read lock released before the write is tried, the order the
     * {@code ReentrantReadWriteLock} javadoc's {@code CachedData} example uses.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_readWriteLock_releasedBeforeWriting() {
        counted(() -> {
            ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
            Map<String, String> cache = new HashMap<>();
            boolean missed;
            rw.readLock().lock();
            try {
                missed = cache.get("k") == null;
            } finally {
                rw.readLock().unlock();
            }
            if (missed && rw.writeLock().tryLock()) {
                try {
                    cache.put("k", "v");
                } finally {
                    rw.writeLock().unlock();
                }
            }
            if (!"v".equals(cache.get("k"))) {
                throw new AssertionError("the write lock was free, so the fill must have run");
            }
        });
    }

    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_tryLock_unlockedOnlyWhenAcquired() {
        counted(() -> {
            Lock write = new StampedLock().asWriteLock();
            write.lock();
            write.unlock();
            if (write.tryLock()) {
                try {
                    Thread.onSpinWait();
                } finally {
                    write.unlock();
                }
            }
        });
    }

    /**
     * Refuses a pass the silent deadlock row would not have earned.
     *
     * <p>Its claim is that the detector saw a clean JVM and said nothing. That holds only if it
     * ran before its twin deadlocked two threads for good, and method order is a weaker guarantee
     * than an assertion. Without this, a reordering would leave the row passing for the opposite
     * reason - silent because the finding was already everywhere - and nothing would say so.
     */
    private static void theDeadlockRowsRanInOrder() {
        CorpusGates.theDeadlockRowsRanInOrder(SILENT_ROW_RAN_ON_A_CLEAN_JVM.get(), DEADLOCK_STARTED.get());
    }

    // --- Through library bytecode -----------------------------------------------------------
    //
    //     Every pair above calls the JDK type from this file, so the substituted call site is one
    //     the test author wrote. That proves the detector's model and says nothing about the
    //     question a user has: does the agent see the same call when it sits three frames down,
    //     inside a jar nobody here compiled? These pairs move the call site into the library. The
    //     body calls a public Guava, Jackson or HikariCP method, and the JDK call the detector is
    //     fed by is an instruction in that library's own class file, woven at load time.
    //
    //     The shape of each pair is the one the JDK rows use - the bug against its fix, through
    //     the same library methods - so a silent half is still evidence of a decision rather than
    //     of a call nobody made.

    /** A fixed instant, so every date-format body formats the same value. */
    private static final Date EPOCH = new Date(0L);

    /** A resolved Jackson type, which is immutable; the builder passed to it is the shared state. */
    private static final JavaType STRING_TYPE =
            TypeFactory.defaultInstance().constructType(String.class);

    /**
     * One Guava hasher for every thread.
     *
     * <p>{@code HashFunction.newHasher()} clones its prototype {@code MessageDigest} into a fresh
     * {@code MessageDigestHasher}, and that hasher's {@code update} is the woven call site. Kept
     * open for the whole run: {@code putBytes} never finishes it, so no body trips the hasher's
     * own single-use check and the digest call is reached on every execution.
     */
    private static final Hasher SHARED_HASHER = Hashing.sha256().newHasher();

    /** One Guava HMAC hasher for every thread; it wraps one {@code Mac}. */
    private static final Hasher SHARED_HMAC_HASHER = Hashing.hmacSha256(HMAC_KEY).newHasher();

    /** One Jackson date format for every thread; it caches its {@code Calendar} on first use. */
    private static final StdDateFormat SHARED_STD_DATE_FORMAT = new StdDateFormat();

    /** The builder every thread hands to Jackson's signature writer. */
    private static final StringBuilder SHARED_SIGNATURE = new StringBuilder();

    /** The lock-order pair's two Guava monitors, static for the reason LOCK_A and LOCK_B are. */
    private static final Monitor MONITOR_A = new Monitor();

    private static final Monitor MONITOR_B = new Monitor();

    /**
     * A Guava monitor another thread occupies for the whole run.
     *
     * <p>{@code tryEnter} is a {@code ReentrantLock.tryLock}, which succeeds for a thread that
     * already holds the lock, so the trick the StampedLock row uses to force a failure does not
     * carry over. A lock held by a thread that is not a worker does: every worker's
     * {@code tryEnter} returns false, whoever else is running, which keeps the outcome structural.
     */
    private static final Monitor OCCUPIED_MONITOR = new Monitor();

    /**
     * Occupies {@link #OCCUPIED_MONITOR} from a daemon thread and returns once it is held.
     *
     * <p>Started before any row, so no detector context exists yet and the daemon's own
     * {@code lock} feeds nothing. It never leaves: the fork exits around it, like the deadlock
     * daemons below.
     */
    private static void occupyTheMonitorFromAnotherThread() {
        Thread occupant = new Thread(() -> {
            OCCUPIED_MONITOR.enter();
            while (true) {
                java.util.concurrent.locks.LockSupport.park();
            }
        }, "corpus-monitor-occupant");
        occupant.setDaemon(true);
        occupant.start();
        while (!OCCUPIED_MONITOR.isOccupied()) {
            Thread.onSpinWait();
        }
    }

    /**
     * Every thread feeds the one Guava hasher.
     *
     * <p>The digest update is inside {@code MessageDigestHashFunction.MessageDigestHasher}, so
     * this body contains no {@code MessageDigest} call for the weaver to substitute. If the
     * detector fires, it heard about the digest from Guava's bytecode.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaHasher_oneHasherForEveryThread() {
        swallowingTheRace(() -> SHARED_HASHER.putBytes(PAYLOAD));
    }

    /** A hasher per hash, which is what {@code HashFunction.newHasher()} is documented to hand out. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaHasher_oneHasherPerHash() {
        swallowingTheRace(() -> Hashing.sha256().newHasher().putBytes(PAYLOAD).hash());
    }

    /**
     * Every thread feeds the one Guava HMAC hasher (#1321).
     *
     * <p>The {@code Mac.update} call is inside {@code MacHashFunction.MacHasher}, so this body
     * contains no {@code Mac} call for the weaver to substitute.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaHmacHasher_oneHasherForEveryThread() {
        swallowingTheRace(() -> SHARED_HMAC_HASHER.putBytes(PAYLOAD));
    }

    /** A hasher per tag, each with a Mac of its own. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaHmacHasher_oneHasherPerTag() {
        swallowingTheRace(() -> Hashing.hmacSha256(HMAC_KEY).newHasher().putBytes(PAYLOAD).hash());
    }

    // --- Confirmed third-party defects (#1707) -----------------------------------------------

    private static JChannel jgroupsChannel;

    private static final Object ONE_SENDER = new Object();

    /** Started before any row, so that its own startup threads are no row's finding. */
    private static void startTheChannel() {
        try {
            jgroupsChannel = new JChannel(new Protocol[] {new SHARED_LOOPBACK(),
                    new SHARED_LOOPBACK_PING(), new NAKACK2(), new UNICAST3(), new STABLE(), new GMS()});
            jgroupsChannel.connect("corpus");
        } catch (Exception e) {
            throw new IllegalStateException("an in-JVM JGroups channel needs no network", e);
        }
    }

    /** Every thread sends through the one channel, and NAKACK2 counts the send on a plain int. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jgroupsSend_everyThreadBumpsTheCounter() {
        counted(() -> send());
    }

    /** The same send, one sender at a time. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jgroupsSend_oneSenderAtATime() {
        counted(() -> {
            synchronized (ONE_SENDER) {
                send();
            }
        });
    }

    private static void send() {
        try {
            jgroupsChannel.send(new ObjectMessage(null, "corpus"));
        } catch (Exception e) {
            throw new AssertionError("a connected channel accepts a multicast", e);
        }
    }

    private static final TextLineEncoder LINE_ENCODER = new TextLineEncoder(StandardCharsets.UTF_8);

    private static final ProtocolCodecSession SHARED_SESSION = new ProtocolCodecSession();

    /** Keeps nothing: the session's own output queue is test scaffolding, not the subject. */
    private static final ProtocolEncoderOutput DISCARD = encoded -> { };

    /** Every thread writes a line to the one session, and MINA keeps one CharsetEncoder for it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_minaTextLine_oneSessionForEveryThread() {
        swallowingTheRace(() -> encodeLine(SHARED_SESSION));
    }

    /** The same line written to a session this call made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_minaTextLine_oneSessionPerCall() {
        swallowingTheRace(() -> encodeLine(new ProtocolCodecSession()));
    }

    private static void encodeLine(ProtocolCodecSession session) {
        try {
            LINE_ENCODER.encode(session, "corpus-line", DISCARD);
        } catch (RuntimeException race) {
            throw race;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Every thread formats through the one Jackson {@code StdDateFormat}.
     *
     * <p>The instance lazily clones a {@code GregorianCalendar} into a field and then reads the
     * year, month and the rest back out of it with {@code Calendar.get}, which is the woven call.
     * Jackson itself never shares one: its own configuration clones the format per use.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonStdDateFormat_oneFormatForEveryThread() {
        swallowingTheRace(() -> SHARED_STD_DATE_FORMAT.format(EPOCH));
    }

    /** The same format call on an instance of its own, so the cached calendar is confined too. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonStdDateFormat_oneFormatPerCall() {
        swallowingTheRace(() -> new StdDateFormat().format(EPOCH));
    }

    /**
     * Every thread asks Jackson to write a type signature into the one builder.
     *
     * <p>{@code TypeBase._classSignature} appends character by character, and those appends are
     * the woven call sites. The builder is reset after each call so the run does not accumulate
     * 240 signatures; the reset races too, which is the point.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonSignature_oneBuilderForEveryThread() {
        swallowingTheRace(() -> {
            STRING_TYPE.getGenericSignature(SHARED_SIGNATURE);
            SHARED_SIGNATURE.setLength(0);
        });
    }

    /** The same signature written into a builder this call made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonSignature_oneBuilderPerCall() {
        swallowingTheRace(() -> {
            StringBuilder mine = new StringBuilder();
            STRING_TYPE.getGenericSignature(mine);
            mine.setLength(0);
        });
    }

    // --- Through a wider static type (#542). The three pairs below reach their JDK object only
    //     through DateFormat, NumberFormat.parse or Appendable, which is how these libraries hold
    //     it. Before the weaver matched those owners, all three firing rows would have been silent.

    /** RFC 1123 text, which StdDateFormat hands to the SimpleDateFormat it keeps as a DateFormat. */
    private static final String RFC_1123_EPOCH = "Thu, 01 Jan 1970 00:00:00 GMT";

    /** One Jackson date format every thread parses RFC 1123 text with. */
    private static final StdDateFormat SHARED_RFC_PARSER = new StdDateFormat();

    /** One DecimalFormat every thread hands to Spring's NumberUtils. */
    private static final java.text.NumberFormat SHARED_NUMBER_FORMAT =
            new java.text.DecimalFormat("#.##",
                    java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT));

    /** The builder every thread hands to Guava's Joiner. */
    private static final StringBuilder SHARED_JOINED = new StringBuilder();

    /** A thread-safe Joiner, as Guava documents; only the builder passed to it is shared state. */
    private static final com.google.common.base.Joiner JOINER =
            com.google.common.base.Joiner.on(',');

    /**
     * Every thread parses RFC 1123 text through the one Jackson {@code StdDateFormat}.
     *
     * <p>{@code StdDateFormat} lazily clones a {@code SimpleDateFormat} into a field typed
     * {@code DateFormat} and calls {@code parse(String, ParsePosition)} on it. The owner of that
     * call is {@code DateFormat}, which is what the weaver could not match.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonRfc1123Parse_oneFormatForEveryThread() {
        swallowingTheRace(() -> {
            try {
                SHARED_RFC_PARSER.parse(RFC_1123_EPOCH);
            } catch (java.text.ParseException raced) {
                // A shared format mangled mid-parse is the bug doing what the bug does.
            }
        });
    }

    /** The same RFC 1123 parse on a format this call built. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_jacksonRfc1123Parse_oneFormatPerCall() {
        swallowingTheRace(() -> {
            try {
                new StdDateFormat().parse(RFC_1123_EPOCH);
            } catch (java.text.ParseException unexpected) {
                throw new IllegalStateException("a confined format parses RFC 1123", unexpected);
            }
        });
    }

    /**
     * Every thread parses with the one DecimalFormat, through Spring's {@code NumberUtils}.
     *
     * <p>{@code parseNumber(String, Class, NumberFormat)} calls {@code NumberFormat.parse} on the
     * format it is handed, which the weaver did not substitute at all while only {@code format}
     * was in its table.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_springParseNumber_oneFormatForEveryThread() {
        swallowingTheRace(() -> org.springframework.util.NumberUtils.parseNumber(
                "12.5", Double.class, SHARED_NUMBER_FORMAT));
    }

    /** The same Spring call with a format built for it. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_springParseNumber_oneFormatPerCall() {
        swallowingTheRace(() -> org.springframework.util.NumberUtils.parseNumber(
                "12.5", Double.class, new java.text.DecimalFormat("#.##",
                        java.text.DecimalFormatSymbols.getInstance(java.util.Locale.ROOT))));
    }

    /**
     * Every thread asks Guava to join into the one builder.
     *
     * <p>{@code Joiner.appendTo(StringBuilder, Iterable)} writes through {@code Appendable}, so
     * the append the detector hears is an {@code Appendable.append} call in Guava's class file.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaJoinerAppendTo_oneBuilderForEveryThread() {
        swallowingTheRace(() -> {
            JOINER.appendTo(SHARED_JOINED, java.util.List.of("a", "b", "c"));
            SHARED_JOINED.setLength(0);
        });
    }

    /** The same join into a builder this call made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaJoinerAppendTo_oneBuilderPerCall() {
        swallowingTheRace(() -> {
            StringBuilder mine = new StringBuilder();
            JOINER.appendTo(mine, java.util.List.of("a", "b", "c"));
            mine.setLength(0);
        });
    }

    /** The Formatter every thread hands to commons-lang3's FormattableUtils. */
    private static final Formatter SHARED_FORMATTABLE_SINK = new Formatter(new StringBuilder());

    /**
     * Every thread asks commons-lang3 to pad a value into the one Formatter.
     *
     * <p>{@code FormattableUtils.append} is the helper a {@code Formattable.formatTo} implementation
     * calls with the {@code Formatter} it was handed; it pads the text and then calls
     * {@code formatter.format(...)} itself. That call is the woven one, in commons-lang3's class
     * file. The class is deprecated in favour of commons-text's copy, which does the same thing.
     */
    @SuppressWarnings("deprecation")
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lang3FormattableAppend_oneFormatterForEveryThread() {
        swallowingTheRace(() -> org.apache.commons.lang3.text.FormattableUtils.append(
                "corpus", SHARED_FORMATTABLE_SINK, 0, 8, -1));
    }

    /** The same padding into a Formatter this call made. */
    @SuppressWarnings("deprecation")
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_lang3FormattableAppend_oneFormatterPerCall() {
        swallowingTheRace(() -> {
            try (Formatter mine = new Formatter(new StringBuilder())) {
                org.apache.commons.lang3.text.FormattableUtils.append("corpus", mine, 0, 8, -1);
            }
        });
    }
    /**
     * Every thread asks Groovy to count the matches in the one Matcher.
     *
     * <p>{@code StringGroovyMethods.getCount(Matcher)} calls {@code reset()} and then
     * {@code find()} in a loop on the Matcher it is given; those calls are in Groovy's class file.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_groovyMatcherCount_oneMatcherForEveryThread() {
        swallowingTheRace(() -> org.codehaus.groovy.runtime.StringGroovyMethods.getCount(
                SHARED_GROOVY_MATCHER));
    }

    /** The same Groovy call on a Matcher this call took from the shared Pattern. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_groovyMatcherCount_oneMatcherPerCall() {
        swallowingTheRace(() -> org.codehaus.groovy.runtime.StringGroovyMethods.getCount(
                PATTERN.matcher(MATCH_INPUT)));
    }

    /**
     * Leaves a Guava monitor after a {@code tryEnter} that returned false.
     *
     * <p>The Monitor javadoc says a boolean enter belongs in the condition of an {@code if}; this
     * is the version that ignores it. {@code leave} calls {@code ReentrantLock.unlock} on a lock
     * the worker never took, which throws, and the unlock is what the detector hears. Both calls
     * are inside Guava.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorTryEnter_leftAfterFailing() {
        swallowingTheRace(() -> {
            OCCUPIED_MONITOR.tryEnter();
            try {
                Thread.onSpinWait();
            } finally {
                OCCUPIED_MONITOR.leave();
            }
        });
    }

    /**
     * The javadoc's own shape, on the occupied monitor and on one this call can enter.
     *
     * <p>The second monitor is there so that this half reaches {@code unlock} as well: a silent
     * row whose only tryEnter always fails would be silent partly because it never unlocked, and
     * the detector keys on the thread's last outcome for a lock, which an honest unlock after a
     * successful tryEnter is the case most likely to be misjudged.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorTryEnter_leftOnlyWhenEntered() {
        swallowingTheRace(() -> {
            if (OCCUPIED_MONITOR.tryEnter()) {
                try {
                    Thread.onSpinWait();
                } finally {
                    OCCUPIED_MONITOR.leave();
                }
            }
            Monitor mine = new Monitor();
            if (mine.tryEnter()) {
                try {
                    Thread.onSpinWait();
                } finally {
                    mine.leave();
                }
            }
        });
    }

    /**
     * Enters a Guava monitor and never leaves it.
     *
     * <p>A monitor per body execution, so the leak cannot block another worker. The lock the
     * detector sees held at analysis is the {@code ReentrantLock} Guava keeps inside it.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorEnter_neverLeft() {
        counted(() -> new Monitor().enter());
    }

    /** Enter, then try/finally leave, which is the first snippet in the Monitor javadoc. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorEnter_leftInFinally() {
        counted(() -> {
            Monitor mine = new Monitor();
            mine.enter();
            try {
                Thread.onSpinWait();
            } finally {
                mine.leave();
            }
        });
    }

    /**
     * Nests two Guava monitors one way and then the other, serialised for the reason the
     * ReentrantLock row gives.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorOrder_nestedBothWays() {
        counted(() -> {
            orderSerialised(() -> {
                MONITOR_A.enter();
                try {
                    MONITOR_B.enter();
                    MONITOR_B.leave();
                } finally {
                    MONITOR_A.leave();
                }
                MONITOR_B.enter();
                try {
                    MONITOR_A.enter();
                    MONITOR_A.leave();
                } finally {
                    MONITOR_B.leave();
                }
            });
        });
    }

    /** The same two monitors, always A before B. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaMonitorOrder_nestedOneWay() {
        counted(() -> {
            orderSerialised(() -> {
                MONITOR_A.enter();
                try {
                    MONITOR_B.enter();
                    MONITOR_B.leave();
                } finally {
                    MONITOR_A.leave();
                }
                MONITOR_A.enter();
                try {
                    MONITOR_B.enter();
                    MONITOR_B.leave();
                } finally {
                    MONITOR_A.leave();
                }
            });
        });
    }

    /**
     * HikariCP's sleep helper, called while occupying a Guava monitor.
     *
     * <p>Two libraries and no JDK call in the body. The lock is taken by Guava's woven
     * {@code lock}, which puts it in the thread's lockset; the sleep is HikariCP's woven
     * {@code Thread.sleep}, which asks the lockset what is held. Neither library knows the other
     * is there, which is how a sleep under a lock is usually written.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_hikariSleep_whileOccupyingAMonitor() {
        counted(() -> {
            Monitor mine = new Monitor();
            mine.enter();
            try {
                UtilityElf.quietlySleep(1);
            } finally {
                mine.leave();
            }
        });
    }

    /** The same monitor traffic and the same sleep, with the sleep after the leave. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_hikariSleep_afterLeavingTheMonitor() {
        counted(() -> {
            Monitor mine = new Monitor();
            mine.enter();
            try {
                Thread.onSpinWait();
            } finally {
                mine.leave();
            }
            UtilityElf.quietlySleep(1);
        });
    }

    /**
     * Waits through Guava on a latch nothing counts down.
     *
     * <p>{@code Uninterruptibles.awaitUninterruptibly} makes the timed {@code await} itself, so
     * the timeout the detector reports is observed in Guava's class file. The body then drops the
     * boolean Guava hands back.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaLatchAwait_timedOut() {
        counted(() -> Uninterruptibles.awaitUninterruptibly(
                new CountDownLatch(1), 1, TimeUnit.MILLISECONDS));
    }

    /** The same Guava await, on a latch this thread counted down first. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaLatchAwait_sawItsCount() {
        counted(() -> {
            CountDownLatch reached = new CountDownLatch(1);
            reached.countDown();
            Uninterruptibles.awaitUninterruptibly(reached, 1, TimeUnit.SECONDS);
        });
    }

    /**
     * Waits through Guava on a latch nothing ever counts down, for the misuse detector.
     *
     * <p>The same body as {@link #agent_guavaLatchAwait_timedOut}, kept apart so each detector's
     * row has its own method and its own report line.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaLatchAwait_neverCountedDown() {
        counted(() -> Uninterruptibles.awaitUninterruptibly(
                new CountDownLatch(1), 1, TimeUnit.MILLISECONDS));
    }

    /** The same Guava await, on a latch this thread counted down first. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaLatchAwait_countedDownBeforeTheAwait() {
        counted(() -> {
            CountDownLatch reached = new CountDownLatch(1);
            reached.countDown();
            Uninterruptibles.awaitUninterruptibly(reached, 1, TimeUnit.SECONDS);
        });
    }

    /**
     * Fills a queue of two through Guava's put before taking anything back.
     *
     * <p>{@code putUninterruptibly} is the woven {@code BlockingQueue.put}. The take goes through
     * Guava too, and is not a substituted call at all, so what the detector counts is the puts.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaQueuePut_filledToCapacity() {
        counted(() -> {
            BlockingQueue<String> saturated = new ArrayBlockingQueue<>(2);
            Uninterruptibles.putUninterruptibly(saturated, "first");
            Uninterruptibles.putUninterruptibly(saturated, "second");
            Uninterruptibles.takeUninterruptibly(saturated);
        });
    }

    /** The same puts and takes, alternated, so the queue never holds more than one. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaQueuePut_drainedAsItFilled() {
        counted(() -> {
            BlockingQueue<String> keepingUp = new ArrayBlockingQueue<>(2);
            Uninterruptibles.putUninterruptibly(keepingUp, "first");
            Uninterruptibles.takeUninterruptibly(keepingUp);
            Uninterruptibles.putUninterruptibly(keepingUp, "second");
            Uninterruptibles.takeUninterruptibly(keepingUp);
        });
    }

    /**
     * Takes a permit through Guava and never gives it back.
     *
     * <p>The acquisition is Guava's woven {@code tryAcquire(int, long, TimeUnit)}. The release
     * in the twin is written here, because Guava has no release helper; the acquisition, which
     * is the half the leak is made of, is the library's in both.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaSemaphore_permitNeverReturned() {
        counted(() -> Uninterruptibles.tryAcquireUninterruptibly(
                new Semaphore(1), 1, 1, TimeUnit.SECONDS));
    }

    /** The same Guava acquisition, with the release in a finally. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_guavaSemaphore_permitReturnedInFinally() {
        counted(() -> {
            Semaphore balanced = new Semaphore(1);
            if (Uninterruptibles.tryAcquireUninterruptibly(balanced, 1, 1, TimeUnit.SECONDS)) {
                try {
                    Thread.onSpinWait();
                } finally {
                    balanced.release();
                }
            }
        });
    }
    // --- Virtual-thread pinning ------------------------------------------------------------

    /** How long both pinning rows block, inside an initializer or outside one. */
    private static final long PIN_MILLIS = 20;

    /**
     * Its initializer blocks, which pins the virtual thread running it on every JDK this project
     * builds on: the JVM cannot unmount a thread with a class initializer on its stack.
     *
     * <p>Touches only public JDK API, since each copy lives in a loader, and so a runtime package,
     * of its own.
     */
    public static final class SleepsInItsInitializer {
        static {
            try {
                Thread.sleep(PIN_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private SleepsInItsInitializer() {
        }
    }

    /**
     * The same class with no initializer to run. An initializer that resolves anything, a
     * {@code System.nanoTime()} for a static field, contends on the parent loader while the VM is
     * running it and pins for that, on six workers at once, which is class loading again.
     */
    public static final class InitializesAtOnce {
        private InitializesAtOnce() {
        }
    }

    /**
     * Initializes a fresh copy of a class whose initializer sleeps, in every round.
     *
     * <p>No call reaches the detector: the JVM emits {@code jdk.VirtualThreadPinned} for the worker
     * and the runner's JFR stream delivers it. A fresh copy per execution makes the same
     * initializer pin in every round, where a class initialized once would pin once and read as
     * class-loading warm-up, which the detector deliberately does not report.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_virtualThreadPinning_blocksInsideAnInitializer() {
        counted(() -> initializeFreshCopy(SleepsInItsInitializer.class));
    }

    /**
     * Loads a fresh copy of a class the same way and blocks for the same time after its
     * initializer returns, where a virtual thread unmounts.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_virtualThreadPinning_blocksOutsideAnInitializer() {
        counted(() -> {
            initializeFreshCopy(InitializesAtOnce.class);
            Thread.sleep(PIN_MILLIS);
        });
    }

    /** Hands out executions in order, so that each round's workers initialize the same class. */
    private static final AtomicInteger INITIALIZING_ROUND_TICKETS = new AtomicInteger();

    /** Computes, without blocking, for {@link #PIN_MILLIS} while it initializes. */
    private static void computeWhileInitializing() {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PIN_MILLIS);
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }

    /** The class the first round initializes. Its initializer computes; it never blocks. */
    public static final class FirstUsedInRound0 {
        static {
            computeWhileInitializing();
        }

        private FirstUsedInRound0() {
        }
    }

    /** The class the second round initializes. */
    public static final class FirstUsedInRound1 {
        static {
            computeWhileInitializing();
        }

        private FirstUsedInRound1() {
        }
    }

    /** The class the third round initializes. */
    public static final class FirstUsedInRound2 {
        static {
            computeWhileInitializing();
        }

        private FirstUsedInRound2() {
        }
    }

    /** The class the fourth round initializes; every later round finds it initialized. */
    public static final class FirstUsedInRound3 {
        static {
            computeWhileInitializing();
        }

        private FirstUsedInRound3() {
        }
    }

    /**
     * Initializes, through one {@code Class.forName} line, a different class in each of the first
     * four rounds, which all six workers reach at once (#1038).
     *
     * <p>One worker runs each initializer and the other five wait for it. On JDK 24 and 25 those
     * waits pin, all at the native {@code Class.forName0} frame, and so does the loader lock they
     * contend on first, at one JDK frame: four one-time initializations at one site and one frame,
     * which read as one pin recurring until the feed keyed a wait by the class it waited for.
     */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_virtualThreadPinning_waitsForADifferentInitializerEachRound() {
        counted(() -> {
            int round = Math.min(INITIALIZING_ROUND_TICKETS.getAndIncrement() / THREADS, 3);
            try {
                Class.forName(FirstUsedInRound0.class.getName().replace("Round0", "Round" + round),
                        true, CorpusAgentPairLaneTest.class.getClassLoader());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /**
     * Classes the fresh loaders delegated to their parent, so that only the first round asks it.
     *
     * <p>Each fresh copy resolves {@code Thread}, its exception types and the agent's hooks through
     * its loader, and the parent takes a per-name lock for each. Six workers doing that at once
     * contend on those locks under the native {@code defineClass} frame, which pins them in every
     * round, in both rows: real pins, of the fixture's class loading rather than of the code the
     * pair is about. Served from here after the first round, the delegation takes no lock.
     */
    private static final ConcurrentHashMap<String, Class<?>> DELEGATED = new ConcurrentHashMap<>();

    /** Defines {@code type} again in a loader of its own and initializes it, running its {@code <clinit>}. */
    private static void initializeFreshCopy(Class<?> type) {
        String name = type.getName();
        byte[] bytes;
        try (java.io.InputStream in = type.getResourceAsStream("/" + name.replace('.', '/') + ".class")) {
            bytes = java.util.Objects.requireNonNull(in, name).readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ClassLoader loader = new ClassLoader(type.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
                if (!className.equals(name)) {
                    Class<?> known = DELEGATED.get(className);
                    if (known == null) {
                        known = super.loadClass(className, resolve);
                        DELEGATED.putIfAbsent(className, known);
                    }
                    return known;
                }
                synchronized (getClassLoadingLock(className)) {
                    Class<?> loaded = findLoadedClass(className);
                    return loaded != null ? loaded : defineClass(className, bytes, 0, bytes.length);
                }
            }
        };
        try {
            Class.forName(name, true, loader);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Deadlock ----------------------------------------------------------------------------

    /** The two monitors the deadlock rows take, in opposite orders. */
    private static final Object DEAD_A = new Object();

    private static final Object DEAD_B = new Object();

    /** True once the deadlocked pair has been started, which is a one-way door. */
    private static final AtomicBoolean DEADLOCK_STARTED = new AtomicBoolean();

    /** What the silent row observed about the JVM it ran in. */
    private static final AtomicBoolean SILENT_ROW_RAN_ON_A_CLEAN_JVM = new AtomicBoolean();

    /**
     * Runs the same monitor traffic with no deadlock anywhere in the JVM.
     *
     * <p>Unlike every other silent row in this lane, this one does not have to call anything to be
     * evidence: {@code DeadlockDetector.analyze()} samples
     * {@code ThreadMXBean.findDeadlockedThreads()} on its own, on every invocation, whether or not
     * the body did a thing. So its silence is the detector deciding, not the detector being
     * unfed - which is the distinction {@link SilentRowPremise} exists to enforce elsewhere.
     *
     * <p>It must run before its twin, because a real deadlock does not end and the JVM is never
     * clean again afterwards. {@code @Order} arranges that; {@link #theDeadlockRowsRanInOrder()}
     * refuses to let the row pass if it ever stops being true.
     */
    @Order(Integer.MAX_VALUE - 1)
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deadlock_noThreadBlockedOnAnother() {
        counted(() -> {
            SILENT_ROW_RAN_ON_A_CLEAN_JVM.set(!DEADLOCK_STARTED.get());
            synchronized (DEAD_A) {
                synchronized (DEAD_B) {
                    Thread.sleep(1);
                }
            }
        });
    }

    /**
     * Deadlocks two daemon threads on the same two monitors and leaves them there.
     *
     * <p>The workers are deliberately not the threads that deadlock.
     * {@code findDeadlockedThreads()} reports any deadlocked thread in the JVM, so the corpus can
     * write a genuine deadlock and still finish its rounds - which is the only way this detector
     * gets a MUST_FIRE row at all. A deadlock among the workers would end the run in a round
     * timeout rather than a finding.
     *
     * <p>The pair is started once and never released, because a deadlock cannot be released. The
     * threads are daemons so the fork can still exit, and this row is ordered last so that nothing
     * else runs in the JVM it has permanently changed.
     */
    @Order(Integer.MAX_VALUE)
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deadlock_twoThreadsBlockedOnEachOther() {
        counted(() -> {
            deadlockTwoDaemonsOnce();
            synchronized (DEAD_C) {
                Thread.sleep(1);
            }
        });
    }

    /** A third monitor, so the firing row's own body cannot join the deadlock it creates. */
    private static final Object DEAD_C = new Object();

    /**
     * Starts the deadlocked pair on the first call and waits for it to be genuinely stuck.
     *
     * <p>Each thread takes one monitor, sleeps long enough for the other to take the other, and
     * then asks for the one it does not have. Neither ever gets it.
     */
    private static void deadlockTwoDaemonsOnce() {
        if (!DEADLOCK_STARTED.compareAndSet(false, true)) {
            return;
        }
        startDaemon("corpus-deadlock-a-then-b", DEAD_A, DEAD_B);
        startDaemon("corpus-deadlock-b-then-a", DEAD_B, DEAD_A);
        settle();
    }

    private static void startDaemon(String name, Object first, Object second) {
        Thread thread = new Thread(() -> {
            synchronized (first) {
                settle();
                synchronized (second) {
                    throw new AssertionError("this row's whole claim is that neither thread "
                            + "reaches the second monitor");
                }
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    /** Long enough for both daemons to hold one monitor and be blocked on the other. */
    private static void settle() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A body that may throw a checked exception, which every coordination row can. */
    @FunctionalInterface
    private interface InterruptibleBody {
        void run() throws InterruptedException;
    }

    // --- Agent-fed detectors whose only pair recorded by hand (#1161, #1162, #1163). Each row is the
    //     mistake as it is written, with nothing told to the detector: one instance in a static field
    //     against one per thread, or a key left on a pool thread against one removed.

    /** Every thread moves the one buffer's cursor. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_byteBuffer_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            SHARED_BUFFER.clear();
            SHARED_BUFFER.putInt(1);
        });
    }

    /** The same calls on a buffer each thread allocated. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_byteBuffer_oneInstancePerThread() {
        swallowingTheRace(() -> {
            ByteBuffer own = ByteBuffer.allocate(16);
            own.clear();
            own.putInt(1);
        });
    }

    /** Every thread encodes through the one encoder, whose javadoc says it is not safe to share. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_charsetEncoder_oneInstanceForEveryThread() {
        swallowingTheRace(() -> encode(SHARED_ENCODER));
    }

    /** The same encode on an encoder each thread made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_charsetEncoder_oneInstancePerThread() {
        swallowingTheRace(() -> encode(StandardCharsets.UTF_8.newEncoder()));
    }

    private static void encode(CharsetEncoder encoder) {
        try {
            encoder.encode(CharBuffer.wrap("corpus"));
        } catch (CharacterCodingException e) {
            throw new AssertionError("ASCII always encodes in UTF-8", e);
        }
    }

    /** Every thread updates the one checksum, so no thread's value is the checksum of its bytes. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_checksum_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_CRC.update(PAYLOAD));
    }

    /** The same update on a checksum each thread made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_checksum_oneInstancePerThread() {
        swallowingTheRace(() -> new CRC32().update(PAYLOAD));
    }

    /** Every thread feeds and drains the one deflater, whose native stream is not synchronized. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deflater_oneInstanceForEveryThread() {
        swallowingTheRace(() -> {
            SHARED_DEFLATER.reset();
            SHARED_DEFLATER.setInput(PAYLOAD);
        });
    }

    /** The same calls on a deflater each thread made and ends. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_deflater_oneInstancePerThread() {
        swallowingTheRace(() -> {
            Deflater own = new Deflater();
            own.reset();
            own.setInput(PAYLOAD);
            own.end();
        });
    }

    /** Every thread draws from the one generator, which its javadoc says is not thread-safe. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_splittableRandom_oneInstanceForEveryThread() {
        swallowingTheRace(() -> assertTrue(SHARED_SPLITTABLE.nextInt(10) < 10));
    }

    /** The same draw from a generator each thread made. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_splittableRandom_oneInstancePerThread() {
        swallowingTheRace(() -> assertTrue(new SplittableRandom().nextInt(10) < 10));
    }

    /** Pooled tasks put a request key in the MDC and leave it for the next task on that thread. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mdc_leftSetOnAPoolThread() {
        counted(() -> awaitOnSharedPool(() -> MDC.put("leaked-request", "r")));
    }

    /** The same put with the key removed in a finally block before the task ends. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_mdc_removedInAFinally() {
        counted(() -> awaitOnSharedPool(() -> {
            try {
                MDC.put("scoped-request", "r");
            } finally {
                MDC.remove("scoped-request");
            }
        }));
    }

    /** Every thread calls the one persistence handle, the way a field in a singleton bean does. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_entityManager_oneInstanceForEveryThread() {
        swallowingTheRace(() -> SHARED_ENTITY_MANAGER.find(String.class, 1L));
    }

    /** The same call on a handle each thread got. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_entityManager_oneInstancePerThread() {
        swallowingTheRace(() -> newEntityManager().find(String.class, 1L));
    }

    /** {@return a handle that finds nothing, a new one each time as an entity manager factory hands out} */
    private static EntityManager newEntityManager() {
        return new EntityManager() {
            @Override
            public <T> T find(Class<T> entityClass, Object primaryKey) {
                return null;
            }
        };
    }

    private static final ByteBuffer SHARED_BUFFER = ByteBuffer.allocate(16);
    private static final CharsetEncoder SHARED_ENCODER = StandardCharsets.UTF_8.newEncoder();
    private static final CRC32 SHARED_CRC = new CRC32();
    private static final Deflater SHARED_DEFLATER = new Deflater();
    private static final SplittableRandom SHARED_SPLITTABLE = new SplittableRandom();
    private static final EntityManager SHARED_ENTITY_MANAGER = newEntityManager();

    // --- The last refusals in this lane. Each firing row makes the JDK call that is the defect, and
    //     its twin makes the call that replaces it, so what the pair shows is the weave telling the
    //     two apart. A detector whose every recorded event is a finding has nothing else to show.

    /** An explicit full collection requested from every worker. */
    @AsyncTest(threads = 2, invocations = 2, timeoutMs = 20_000, detectAll = true)
    void agent_systemGc_collectionRequestedByTheBody() {
        counted(() -> System.gc());
    }

    /**
     * A housekeeping method of the code's own that happens to be called {@code gc}, beside the read
     * of the heap a caller usually wanted. A weave matching the name alone would report this.
     */
    @AsyncTest(threads = 2, invocations = 2, timeoutMs = 20_000, detectAll = true)
    void agent_systemGc_ownHousekeepingAndAHeapRead() {
        counted(() -> {
            HOUSEKEEPING.gc();
            assertTrue(Runtime.getRuntime().freeMemory() >= 0);
        });
    }

    /** A cache's own eviction pass, named as such caches name it. */
    private static final class Housekeeping {
        private final ConcurrentHashMap<String, String> entries = new ConcurrentHashMap<>();

        void gc() {
            entries.clear();
        }
    }

    private static final Housekeeping HOUSEKEEPING = new Housekeeping();

    /** A published value overwritten, so a stage that already ran saw something else. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_obtrudeValue_overwritesAPublishedValue() {
        counted(() -> overwrittenAfterCompletion(new CompletableFuture<>()));
    }

    /** The second completion loses and the published value stands, which is what complete promises. */
    @AsyncTest(threads = THREADS, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_obtrudeValue_completeLeavesThePublishedValue() {
        counted(() -> completedTwice(new CompletableFuture<>()));
    }

    private static void overwrittenAfterCompletion(CompletableFuture<String> future) {
        future.complete("first");
        future.obtrudeValue("second");
    }

    private static void completedTwice(CompletableFuture<String> future) {
        future.complete("first");
        future.complete("second");
    }

    /**
     * A retry loop whose permit nobody ever releases: the workers spin until the round times out and
     * the runner interrupts them. The lane expects that timeout, and nothing else, through
     * {@link ExpectedRoundTimeout}.
     */
    @AsyncTest(threads = 2, invocations = 1, timeoutMs = 2_000, detectAll = true)
    @ExtendWith(ExpectedRoundTimeout.class)
    void agent_retryLoop_permitNeverReleased() {
        counted(() -> retryThenRelease(NEVER_RELEASED_PERMIT));
    }

    /** The same retry loop on a permit its holder gives back, so every worker finishes. */
    @AsyncTest(threads = 2, invocations = INVOCATIONS, timeoutMs = 20_000, detectAll = true)
    void agent_retryLoop_permitReleasedByItsHolder() {
        counted(() -> retryThenRelease(RELEASED_PERMIT));
    }

    private static void retryThenRelease(AtomicBoolean permit) {
        while (!permit.compareAndSet(false, true)) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            Thread.onSpinWait();
        }
        permit.set(false);
    }

    private static final AtomicBoolean NEVER_RELEASED_PERMIT = new AtomicBoolean(true);
    private static final AtomicBoolean RELEASED_PERMIT = new AtomicBoolean();

    /**
     * Runs {@code body} and counts the execution.
     *
     * <p>Nothing in this lane interrupts a worker, so an {@code InterruptedException} here is the
     * harness misbehaving rather than the subject. It fails the run rather than being folded into
     * the silence a row might be claiming.
     *
     * @param body the JDK calls under measurement
     */
    private static void counted(InterruptibleBody body) {
        CorpusRecorder.countBodyExecution();
        try {
            body.run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("nothing in this lane interrupts a worker", e);
        }
    }

    /**
     * Runs {@code body}, discarding whatever the race throws out of it.
     *
     * <p>The shared rows exist to be raced, and these JDK types fail the race by throwing:
     * {@code ArrayIndexOutOfBoundsException} out of a builder's array copy, {@code
     * IllegalStateException} out of a matcher with no match in progress, {@code
     * NumberFormatException} out of a date format's own calendar. The substituted call site has
     * already reported by then. Only unchecked exceptions are caught, so a failure in the harness
     * itself still fails the run.
     *
     * @param body the JDK calls under measurement
     */
    private static void swallowingTheRace(Runnable body) {
        // The corpus's own bookkeeping, not a detector feed: without it the report would print
        // "Body executions: 0" for a lane that ran 3,360 of them. Counted here rather than in the
        // fourteen bodies so that it cannot drift between a pair's two halves.
        CorpusRecorder.countBodyExecution();
        try {
            body.run();
        } catch (RuntimeException expected) {
            // The bug, behaving like the bug. See the javadoc.
        }
    }

    private static javax.crypto.SecretKey newHmacKey() {
        try {
            return javax.crypto.KeyGenerator.getInstance("HmacSHA256").generateKey();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JRE ships HmacSHA256", e);
        }
    }

    private static javax.crypto.Mac newMac() {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(HMAC_KEY);
            return mac;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("every JRE ships HmacSHA256", e);
        }
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every JRE", e);
        }
    }
}
