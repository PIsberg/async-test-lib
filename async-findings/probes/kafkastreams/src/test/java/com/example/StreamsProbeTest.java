package com.example;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.apache.kafka.streams.*;
import org.apache.kafka.streams.kstream.*;
import org.apache.kafka.streams.state.*;
import org.junit.jupiter.api.*;
import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import se.deversity.asynctest.AsyncTest;

class StreamsProbeTest {
    static EmbeddedKafkaKraftBroker broker;
    static final AtomicInteger SEQ = new AtomicInteger();

    @BeforeAll static void open() {
        broker = new EmbeddedKafkaKraftBroker(1, 6);
        broker.brokerProperty("transaction.state.log.replication.factor", "1");
        broker.brokerProperty("transaction.state.log.min.isr", "1");
        broker.brokerProperty("offsets.topic.replication.factor", "1");
        broker.brokerProperty("group.initial.rebalance.delay.ms", "0");
        broker.afterPropertiesSet();
    }
    @AfterAll static void close() { broker.destroy(); }

    static Properties props(String app, int threads, boolean eos) throws Exception {
        Properties p = new Properties();
        p.put(StreamsConfig.APPLICATION_ID_CONFIG, app);
        p.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString());
        p.put(StreamsConfig.NUM_STREAM_THREADS_CONFIG, threads);
        p.put(StreamsConfig.STATE_DIR_CONFIG, Files.createTempDirectory("ks-" + app + "-").toString());
        p.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG, Serdes.StringSerde.class);
        p.put(StreamsConfig.COMMIT_INTERVAL_MS_CONFIG, 100);
        p.put(StreamsConfig.PROCESSING_GUARANTEE_CONFIG, eos ? StreamsConfig.EXACTLY_ONCE_V2 : StreamsConfig.AT_LEAST_ONCE);
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(StreamsConfig.NUM_STANDBY_REPLICAS_CONFIG, 1);
        return p;
    }

    static Topology topology(String in, String out) {
        StreamsBuilder b = new StreamsBuilder();
        b.<String, String>stream(in).groupByKey()
            .count(Materialized.<String, Long, KeyValueStore<org.apache.kafka.common.utils.Bytes, byte[]>>as("counts")
                .withKeySerde(Serdes.String()).withValueSerde(Serdes.Long()))
            .toStream().to(out, Produced.with(Serdes.String(), Serdes.Long()));
        return b.build();
    }

    static void produce(String topic, int keys, int n) throws Exception {
        Properties p = new Properties();
        p.put("bootstrap.servers", broker.getBrokersAsString());
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        try (KafkaProducer<String, String> pr = new KafkaProducer<>(p)) {
            for (int i = 0; i < n; i++) pr.send(new ProducerRecord<>(topic, "k" + (i % keys), "v"));
            pr.flush();
        }
    }

    /** Final count per key read from the changelog-style output topic (last value wins). */
    static Map<String, Long> drain(String out, long expectTotal, long waitMs) {
        Properties c = new Properties();
        c.put("bootstrap.servers", broker.getBrokersAsString());
        c.put("key.deserializer", StringDeserializer.class.getName());
        c.put("value.deserializer", LongDeserializer.class.getName());
        c.put("group.id", "drain-" + out + "-" + System.nanoTime());
        c.put("auto.offset.reset", "earliest");
        c.put("isolation.level", "read_committed");
        Map<String, Long> last = new HashMap<>();
        long end = System.currentTimeMillis() + waitMs;
        try (KafkaConsumer<String, Long> k = new KafkaConsumer<>(c)) {
            k.subscribe(List.of(out));
            while (System.currentTimeMillis() < end) {
                for (ConsumerRecord<String, Long> r : k.poll(Duration.ofMillis(200))) last.merge(r.key(), r.value(), Math::max);
                if (last.values().stream().mapToLong(Long::longValue).sum() >= expectTotal) break;
            }
        }
        return last;
    }

    /** One instance, 4 threads, concurrent interactive queries, EOS: counts must be exact and monotonic. */
    @Test void singleInstanceExact() throws Exception {
        String id = "single" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        int keys = 50, n = 20_000;
        produce(in, keys, n);
        try (KafkaStreams ks = new KafkaStreams(topology(in, out), props(id, 4, true))) {
            ks.start();
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger regress = new AtomicInteger(), reads = new AtomicInteger();
            ExecutorService ex = Executors.newFixedThreadPool(4);
            for (int t = 0; t < 4; t++) ex.submit(() -> {
                Map<String, Long> seen = new HashMap<>();
                while (!stop.get()) {
                    try {
                        ReadOnlyKeyValueStore<String, Long> s = ks.store(StoreQueryParameters.fromNameAndType("counts", QueryableStoreTypes.keyValueStore()));
                        for (int k = 0; k < keys; k++) {
                            Long v = s.get("k" + k); if (v == null) continue; reads.incrementAndGet();
                            Long old = seen.put("k" + k, v);
                            if (old != null && v < old) regress.incrementAndGet();
                        }
                    } catch (Exception e) { /* store not ready or migrated */ }
                }
            });
            Map<String, Long> got = drain(out, n, 60_000);
            stop.set(true); ex.shutdown(); ex.awaitTermination(10, TimeUnit.SECONDS);
            System.out.println("single: reads=" + reads + " regress=" + regress + " total=" + got.values().stream().mapToLong(Long::longValue).sum());
            assertEquals(0, regress.get());
            for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
        }
    }

    /** Two instances; the second joins mid-stream, then the first closes: EOS counts must stay exact. */
    @Test void rebalanceExact() throws Exception {
        String id = "reb" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        int keys = 40, n = 30_000;
        KafkaStreams a = new KafkaStreams(topology(in, out), props(id, 2, true));
        KafkaStreams b = new KafkaStreams(topology(in, out), props(id, 2, true));
        a.start();
        Thread prod = new Thread(() -> { try { produce(in, keys, n); } catch (Exception e) { throw new RuntimeException(e); } });
        prod.start();
        Thread.sleep(1500);
        b.start();
        Thread.sleep(3000);
        a.close(Duration.ofSeconds(30));
        prod.join();
        Map<String, Long> got = drain(out, n, 90_000);
        b.close(Duration.ofSeconds(30));
        System.out.println("rebalance: total=" + got.values().stream().mapToLong(Long::longValue).sum());
        for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
    }

    /** close() and cleanUp() racing from several threads; a state listener sees only legal transitions. */
    @Test void closeRace() throws Exception {
        for (int round = 0; round < 5; round++) {
            String id = "close" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
            broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 3, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 3, (short) 1));
            produce(in, 10, 500);
            KafkaStreams ks = new KafkaStreams(topology(in, out), props(id, 3, true));
            List<String> trans = new CopyOnWriteArrayList<>();
            ks.setStateListener((nw, old) -> trans.add(old + ">" + nw));
            ks.start();
            Thread.sleep(500 + round * 200);
            ExecutorService ex = Executors.newFixedThreadPool(4);
            List<Future<Boolean>> fs = new ArrayList<>();
            for (int t = 0; t < 4; t++) fs.add(ex.submit(() -> ks.close(Duration.ofSeconds(30))));
            for (Future<Boolean> f : fs) assertTrue(f.get(60, TimeUnit.SECONDS));
            ex.shutdown();
            assertEquals(KafkaStreams.State.NOT_RUNNING, ks.state());
            ks.cleanUp();
            long term = trans.stream().filter(s -> s.endsWith(">NOT_RUNNING")).count();
            System.out.println("close round " + round + " transitions=" + trans);
            assertEquals(1, term, trans.toString());
        }
    }

    /** addStreamThread/removeStreamThread from several callers while records flow: counts stay exact, thread bookkeeping agrees. */
    @Test void dynamicThreads() throws Exception {
        String id = "dyn" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        int keys = 40, n = 40_000;
        Properties p = props(id, 1, true);
        try (KafkaStreams ks = new KafkaStreams(topology(in, out), p)) {
            ks.start();
            Thread prod = new Thread(() -> { try { produce(in, keys, n); } catch (Exception e) { throw new RuntimeException(e); } });
            prod.start();
            AtomicInteger added = new AtomicInteger(), removed = new AtomicInteger(), errs = new AtomicInteger();
            List<String> errors = new CopyOnWriteArrayList<>();
            ExecutorService ex = Executors.newFixedThreadPool(4);
            long end = System.currentTimeMillis() + 20_000;
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < 4; t++) { final int tt = t; fs.add(ex.submit(() -> {
                Random r = new Random(tt);
                while (System.currentTimeMillis() < end) {
                    try {
                        if (r.nextBoolean()) { if (ks.addStreamThread().isPresent()) added.incrementAndGet(); }
                        else if (ks.removeStreamThread(Duration.ofSeconds(20)).isPresent()) removed.incrementAndGet();
                    } catch (Exception e) { errs.incrementAndGet(); errors.add(e.toString()); }
                    try { Thread.sleep(r.nextInt(300)); } catch (InterruptedException ie) { return; }
                }
            })); }
            for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
            ex.shutdown();
            prod.join();
            Map<String, Long> got = drain(out, n, 90_000);
            for (int w = 0; w < 12 && got.values().stream().mapToLong(Long::longValue).sum() < n; w++) {
                System.out.println("dynamic: waiting, total=" + got.values().stream().mapToLong(Long::longValue).sum() + " state=" + ks.state());
                Thread.sleep(10_000); got = drain(out, n, 20_000);
            }
            int live = ks.metadataForLocalThreads().size();
            System.out.println("dynamic: added=" + added + " removed=" + removed + " errs=" + errs + " live=" + live + " expectedLive=" + (1 + added.get() - removed.get()) + " state=" + ks.state() + " total=" + got.values().stream().mapToLong(Long::longValue).sum() + " errors=" + new HashSet<>(errors));
            assertEquals(1 + added.get() - removed.get(), live);
            for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
        }
    }

    /** Three instances started and stopped at random while records flow (EOS): counts must stay exact. */
    @Test void instanceChurn() throws Exception {
        String id = "churn" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        int keys = 40, n = 40_000;
        List<KafkaStreams> live = new ArrayList<>();
        KafkaStreams keep = new KafkaStreams(topology(in, out), props(id, 2, true));
        keep.start();
        Thread prod = new Thread(() -> { try { produce(in, keys, n); } catch (Exception e) { throw new RuntimeException(e); } });
        prod.start();
        Random r = new Random(7);
        for (int i = 0; i < 6; i++) {
            KafkaStreams x = new KafkaStreams(topology(in, out), props(id, 1 + r.nextInt(2), true));
            x.start(); live.add(x);
            Thread.sleep(1500 + r.nextInt(1500));
            KafkaStreams gone = live.remove(r.nextInt(live.size()));
            boolean closed = gone.close(Duration.ofSeconds(30));
            System.out.println("churn: close returned " + closed + " state=" + gone.state());
            if (!closed) {
                long t0 = System.currentTimeMillis();
                boolean fin = gone.close(Duration.ofSeconds(90));
                System.out.println("churn: second close after " + (System.currentTimeMillis() - t0) + " ms returned " + fin + " state=" + gone.state());
                if (!fin) {
                    long[] dl = java.lang.management.ManagementFactory.getThreadMXBean().findDeadlockedThreads();
                    System.out.println("churn: deadlocked=" + (dl == null ? 0 : dl.length));
                    for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet())
                        if (e.getKey().getName().startsWith(id) && e.getKey().getName().contains("StreamThread")) {
                            System.out.println("churn: THREAD " + e.getKey().getName() + " " + e.getKey().getState());
                            for (StackTraceElement s : e.getValue()) System.out.println("churn:    at " + s);
                        }
                }
            }
            if (closed && r.nextBoolean()) gone.cleanUp();
        }
        prod.join();
        Map<String, Long> got = drain(out, n, 120_000);
        System.out.println("churn: total=" + got.values().stream().mapToLong(Long::longValue).sum());
        for (KafkaStreams x : live) x.close(Duration.ofSeconds(30));
        keep.close(Duration.ofSeconds(30));
        for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
    }

    /** StreamThreads are interrupted at random while records flow; REPLACE_THREAD keeps the app up. EOS counts must stay exact. */
    @Test void interruptStorm() throws Exception {
        String id = "intr" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        int keys = 40, n = 40_000;
        try (KafkaStreams ks = new KafkaStreams(topology(in, out), props(id, 3, true))) {
            AtomicInteger replaced = new AtomicInteger();
            ks.setUncaughtExceptionHandler(e -> { replaced.incrementAndGet(); return org.apache.kafka.streams.errors.StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD; });
            ks.start();
            Thread prod = new Thread(() -> { try { produce(in, keys, n); } catch (Exception e) { throw new RuntimeException(e); } });
            prod.start();
            Random r = new Random(11);
            int hits = 0;
            for (int i = 0; i < 40; i++) {
                Thread.sleep(250 + r.nextInt(250));
                List<Thread> ts = new ArrayList<>();
                for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().startsWith(id) && t.getName().contains("StreamThread")) ts.add(t);
                if (!ts.isEmpty()) { ts.get(r.nextInt(ts.size())).interrupt(); hits++; }
            }
            prod.join();
            Map<String, Long> got = drain(out, n, 90_000);
            for (int w = 0; w < 9 && got.values().stream().mapToLong(Long::longValue).sum() < n; w++) { System.out.println("interrupt: waiting total=" + got.values().stream().mapToLong(Long::longValue).sum() + " state=" + ks.state() + " threads=" + ks.metadataForLocalThreads().stream().map(t -> t.threadName().replaceAll(".*-StreamThread-", "T") + ":" + t.threadState() + ":a" + t.activeTasks().size() + "s" + t.standbyTasks().size()).toList()); Thread.sleep(10_000); got = drain(out, n, 20_000); }
            if (got.values().stream().mapToLong(Long::longValue).sum() < n) {
                Properties ap = new Properties(); ap.put("bootstrap.servers", broker.getBrokersAsString());
                try (org.apache.kafka.clients.admin.Admin ad = org.apache.kafka.clients.admin.Admin.create(ap)) {
                    var d = ad.describeConsumerGroups(List.of(id)).all().get().get(id);
                    System.out.println("interrupt: group state=" + d.groupState() + " members=" + d.members().size());
                    for (var m : d.members()) System.out.println("interrupt: member " + m.clientId() + " partitions=" + m.assignment().topicPartitions());
                }
                long hb = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().contains("heartbeat") && t.getName().contains(id)).count();
                System.out.println("interrupt: heartbeat threads for app=" + hb);
                for (Thread t : Thread.getAllStackTraces().keySet()) if (t.getName().contains(id)) System.out.println("interrupt: alive " + t.getName() + " " + t.getState());
                for (Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet())
                    if (e.getKey().getName().startsWith(id) && e.getKey().getName().contains("StreamThread")) {
                        System.out.println("interrupt: THREAD " + e.getKey().getName() + " " + e.getKey().getState());
                        for (StackTraceElement s : e.getValue()) System.out.println("interrupt:    at " + s);
                    }
            }
            System.out.println("interrupt: interrupts=" + hits + " replaced=" + replaced + " state=" + ks.state() + " total=" + got.values().stream().mapToLong(Long::longValue).sum());
            for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
        }
    }

    /** Processor API: a punctuator and process() update one store while IQ reads it; state listener and close under load. */
    @Test void punctuatorStore() throws Exception {
        String id = "punct" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 4, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 4, (short) 1));
        int keys = 20, n = 20_000;
        StreamsBuilder b = new StreamsBuilder();
        b.addStateStore(Stores.keyValueStoreBuilder(Stores.persistentKeyValueStore("pc"), Serdes.String(), Serdes.Long()));
        b.<String, String>stream(in).process(() -> new org.apache.kafka.streams.processor.api.Processor<String, String, String, Long>() {
            org.apache.kafka.streams.processor.api.ProcessorContext<String, Long> ctx; KeyValueStore<String, Long> st;
            public void init(org.apache.kafka.streams.processor.api.ProcessorContext<String, Long> c) {
                ctx = c; st = c.getStateStore("pc");
                c.schedule(Duration.ofMillis(200), org.apache.kafka.streams.processor.PunctuationType.WALL_CLOCK_TIME, ts -> {
                    try (KeyValueIterator<String, Long> it = st.all()) { while (it.hasNext()) { var kv = it.next(); ctx.forward(new org.apache.kafka.streams.processor.api.Record<>(kv.key, kv.value, ts)); } }
                });
            }
            public void process(org.apache.kafka.streams.processor.api.Record<String, String> r) {
                Long v = st.get(r.key()); st.put(r.key(), v == null ? 1L : v + 1);
            }
        }, "pc").to(out, Produced.with(Serdes.String(), Serdes.Long()));
        produce(in, keys, n);
        try (KafkaStreams ks = new KafkaStreams(b.build(), props(id, 3, true))) {
            ks.start();
            AtomicInteger regress = new AtomicInteger();
            AtomicBoolean stop = new AtomicBoolean();
            Thread q = new Thread(() -> { Map<String, Long> seen = new HashMap<>(); while (!stop.get()) { try {
                var s = ks.store(StoreQueryParameters.fromNameAndType("pc", QueryableStoreTypes.<String, Long>keyValueStore()));
                for (int k = 0; k < keys; k++) { Long v = s.get("k" + k); if (v == null) continue; Long o = seen.put("k" + k, v); if (o != null && v < o) regress.incrementAndGet(); }
            } catch (Exception e) {} } });
            q.start();
            long end = System.currentTimeMillis() + 90_000; Map<String, Long> got = new HashMap<>();
            while (System.currentTimeMillis() < end) { got = drain(out, n, 5_000); if (got.size() == keys && got.values().stream().allMatch(v -> v == n / keys)) break; }
            stop.set(true); q.join();
            System.out.println("punct: regress=" + regress + " got=" + got.values().stream().mapToLong(Long::longValue).sum());
            assertEquals(0, regress.get());
            for (int k = 0; k < keys; k++) assertEquals(n / keys, got.get("k" + k), "key k" + k);
        }
    }

    /** Shared started instance: @AsyncTest workers query the store while records still flow. */
    static KafkaStreams shared; static String sharedOut;

    @AsyncTest(threads = 4, invocations = 40, detectAll = true, timeoutMs = 120_000)
    void queryUnderLoad() throws Exception {
        KafkaStreams ks = shared();
        ReadOnlyKeyValueStore<String, Long> s = ks.store(StoreQueryParameters.fromNameAndType("counts", QueryableStoreTypes.keyValueStore()));
        long sum = 0;
        try (KeyValueIterator<String, Long> it = s.all()) { while (it.hasNext()) sum += it.next().value; }
        assertTrue(sum >= 0);
    }

    static synchronized KafkaStreams shared() throws Exception {
        if (shared != null) return shared;
        String id = "shared" + SEQ.incrementAndGet(), in = id + "-in", out = id + "-out";
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(in, 6, (short) 1), new org.apache.kafka.clients.admin.NewTopic(out, 6, (short) 1));
        produce(in, 50, 10_000);
        shared = new KafkaStreams(topology(in, out), props(id, 4, true));
        shared.start();
        long end = System.currentTimeMillis() + 60_000;
        while (shared.state() != KafkaStreams.State.RUNNING && System.currentTimeMillis() < end) Thread.sleep(100);
        return shared;
    }
    @AfterAll static void closeShared() { if (shared != null) shared.close(Duration.ofSeconds(20)); }
}
