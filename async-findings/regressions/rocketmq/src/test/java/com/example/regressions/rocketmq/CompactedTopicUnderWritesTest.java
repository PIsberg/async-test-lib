package com.example.regressions.rocketmq;

// caught-by #1918: INVARIANT

import org.apache.rocketmq.client.consumer.DefaultLitePullConsumer;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static com.example.regressions.rocketmq.Runs.causeChain;
import static com.example.regressions.rocketmq.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache RocketMQ 5.5.1, compacted topics ({@code cleanup.policy=COMPACTION}): compacting a topic
 * while producers write to it loses the newest acknowledged value of its keys (async-findings
 * report 81, #1918). {@code CompactionLog.replaceFiles} swaps the compacted files into the live log
 * with {@code getMappedFiles().clear()} then {@code addAll(...)}, holding only
 * {@code readMessageLock}, while a writer holds only {@code putMessageLock}. A writer that asks
 * {@code isEmptyOrCurrentFileFull()} between the two calls is told yes, rolls a new file at offset 0,
 * which is the name of the compacted head, and writes over it from position 0. Nothing is reported
 * to a producer or a consumer.
 *
 * <p>Invariant: a compacted topic may drop old values of a key, never the newest one the producer
 * got {@code SEND_OK} for. Workload, as in the report's probe: one broker in this JVM, compaction
 * every second, a topic with 2 queues, 8 writers of 400 keys each with rising versions, the first
 * 200 keys of each written once and never again, for {@value #WRITE_SECONDS} s; then a new consumer
 * reads the topic from the beginning and compares every key with its last acknowledged version.
 *
 * <p>The gap is widened to {@value SwapWindow#PAUSE_MS} ms by {@link SwapWindow}, which says why
 * and why that is still the released code's behaviour; unwidened, the report lost keys in 4 of 7
 * runs of 120 to 300 s. The twin is the same workload, pause included, with the swap held under
 * the compaction log's {@code putMessageLock} from the first copy of the live list until both lists
 * are filled again, the report's candidate fix; it must show at least {@value #MIN_SWAPS} swaps
 * during the writes, all 1,600 keys that are written once acknowledged, and no acknowledged key
 * missing or older.
 *
 * <p>Linux only ({@code @EnabledOnOs(LINUX)}, a platform requirement, not a skip): on Windows,
 * 5.5.1 cannot compact at all. Its first round fails to rename the mapped files it replaces
 * ({@code move file ... failed}, {@code ClosedChannelException}, then {@code AccessDeniedException}
 * moving the compacted file over it), and the JVM dies with {@code EXCEPTION_ACCESS_VIOLATION} in
 * {@code DirectByteBuffer.getLong}. Seen on Windows 11 with JDK 21.0.13.1, with and without
 * {@link SwapWindow} installed, so the swap this test pins is never reached there. macOS was not run.
 */
class CompactedTopicUnderWritesTest {

    static final int WRITERS = 8;
    static final int QUEUES = 2;
    /** Keys k0 to k1599: each writer's first 200, written once and never again. */
    static final int ONCE_KEYS = WRITERS * 200;
    static final int WRITE_SECONDS = 15;
    static final int MIN_SWAPS = 2;

    private static void run(String name, boolean underPutLock) throws Throwable {
        try (EmbeddedBroker mq = new EmbeddedBroker(name)) {
            String topic = name;
            mq.compactedTopic(topic, QUEUES);
            DefaultMQProducer producer = mq.producer("p-" + name);
            try {
                for (int q = 0; q < QUEUES; q++) {
                    int queue = q;
                    producer.send(message(topic, "warm-up", 0), (list, msg, arg) -> list.get(queue), null);
                }
                SwapWindow.Swap[] swaps = SwapWindow.install(mq.broker, topic, QUEUES, underPutLock);
                Map<String, Long> acked = new ConcurrentHashMap<>();
                AtomicLong sends = new AtomicLong();
                AtomicInteger bodies = new AtomicInteger();
                AsyncTestRunner.run(config(WRITERS, 1).build(), () -> {
                    int writer = bodies.getAndIncrement();
                    AsyncTestContext.rendezvous(); // all writers start together
                    write(producer, topic, writer, acked, sends, System.currentTimeMillis() + WRITE_SECONDS * 1_000L);
                    AsyncTestContext.rendezvous(); // all writes have stopped
                    if (writer == 0) {
                        verify(mq.namesrv, topic, acked, sends.get(), swaps);
                    }
                });
            } finally {
                producer.shutdown();
            }
        }
    }

    /** One writer: 400 keys of its own with rising versions, the first 200 written once early and never again. */
    private static void write(DefaultMQProducer p, String topic, int writer, Map<String, Long> acked, AtomicLong sends, long end) {
        Random r = new Random(writer);
        for (long version = 1; System.currentTimeMillis() < end; version++) {
            // only compaction can lose a key that is written once
            String key = "k" + (writer + WRITERS * (version <= 200 ? (int) version - 1 : 200 + r.nextInt(200)));
            // a key written once is retried until acknowledged, so the twin's check that every one
            // was written cannot fail on one send that timed out on a slow runner
            for (int tries = version <= 200 ? 5 : 1; tries > 0; tries--) {
                try {
                    if (p.send(message(topic, key, version), (list, msg, arg) -> list.get(Math.floorMod(arg.hashCode(), list.size())), key)
                            .getSendStatus() == SendStatus.SEND_OK) {
                        acked.put(key, version);
                        sends.incrementAndGet();
                        break;
                    }
                } catch (Exception unacknowledged) {
                    // the key's expected value stays at its last acknowledged version
                }
            }
            EmbeddedBroker.sleep(1);
        }
    }

    private static Message message(String topic, String key, long version) {
        Message m = new Message(topic, (version + ":" + "x".repeat(200)).getBytes(StandardCharsets.UTF_8));
        m.setKeys(key);
        return m;
    }

    private static void verify(String namesrv, String topic, Map<String, Long> acked, long sends, SwapWindow.Swap[] swaps) throws Exception {
        int swapped = Arrays.stream(swaps).mapToInt(s -> s.swaps.get()).sum();
        EmbeddedBroker.sleep(5_000); // the dispatch to the compaction log settles
        Map<String, Long> seen = read(namesrv, topic);
        long missing = acked.keySet().stream().filter(k -> !seen.containsKey(k)).count();
        long older = acked.entrySet().stream().filter(e -> seen.containsKey(e.getKey()) && seen.get(e.getKey()) < e.getValue()).count();
        int rolledIntoEmpty = Arrays.stream(swaps).mapToInt(s -> s.rolledIntoEmptyLog.get()).sum();
        String counts = "missing=" + missing + " older than acknowledged=" + older + " of " + acked.size()
                + " acknowledged keys; " + sends + " acknowledged sends, " + swapped + " swaps during the writes, "
                + rolledIntoEmpty + " files a writer rolled into the emptied live log";
        System.out.println("RESULT " + topic + ": " + counts);
        if (missing + older > 0) {
            throw new AssertionError("compaction lost the newest acknowledged value of " + (missing + older) + " keys: " + counts);
        }
        long writtenOnce = IntStream.range(0, ONCE_KEYS).filter(k -> acked.containsKey("k" + k)).count();
        if (writtenOnce != ONCE_KEYS || swapped < MIN_SWAPS) {
            throw new AssertionError("the run did not do the work it checks: " + counts);
        }
    }

    /**
     * A new consumer group reads every queue from the first offset; the newest version seen per key.
     * It subscribes rather than calling {@code seekToBegin} after {@code assign}: the seek cancels the
     * pull tasks {@code assign} started, a pull thread interrupted inside a send closes the connection
     * they share, and the seek's own request on it then fails (seen in this test's first Linux run,
     * and by the report's probe).
     */
    private static Map<String, Long> read(String namesrv, String topic) throws Exception {
        DefaultLitePullConsumer c = new DefaultLitePullConsumer("g-" + topic);
        c.setNamesrvAddr(namesrv);
        c.setInstanceName("reader-" + topic);
        c.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        c.setAutoCommit(false);
        c.setPullBatchSize(32);
        c.subscribe(topic, "*");
        c.start();
        try {
            Map<String, Long> seen = new HashMap<>();
            long records = 0;
            long quietSince = System.currentTimeMillis();
            long end = quietSince + 90_000;
            while (System.currentTimeMillis() < end && (records == 0 || System.currentTimeMillis() - quietSince < 5_000)) {
                for (MessageExt m : c.poll(500)) {
                    records++;
                    quietSince = System.currentTimeMillis();
                    String body = new String(m.getBody(), StandardCharsets.UTF_8);
                    seen.merge(m.getKeys(), Long.parseLong(body.substring(0, body.indexOf(':'))), Math::max);
                }
            }
            return seen;
        } finally {
            c.shutdown();
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void compactingWhileProducersWriteLosesTheNewestAcknowledgedValueOfKeys() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("buggy", false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("compaction lost the newest acknowledged value of"), chain);
        // the loss came through the window, not from a reader that received nothing
        assertTrue(chain.matches("(?s).*[1-9]\\d* files a writer rolled into the emptied live log.*"), chain);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void theSameSwapUnderThePutLockKeepsTheNewestValueOfEveryKey() throws Throwable {
        run("twin", true);
    }
}
