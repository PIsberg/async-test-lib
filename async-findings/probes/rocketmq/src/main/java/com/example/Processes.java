package com.example;

import static com.example.Plain.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.*;

/**
 * No async-test-lib: the compaction scenario with the broker in a process of its own, stopped with SIGTERM and
 * started again, so nothing of the old broker can outlive a restart. Run on Linux.
 */
public final class Processes {
    static final int QUEUES = 2, KEYS = 3200;
    static Process server;
    static BufferedReader out;
    static Path dir;
    static int namesrvPort, brokerPort;

    public static void main(String[] args) throws Exception {
        if (args.length > 0 || System.getProperty("serve") != null) {
            serve();
            return;
        }
        try {
            for (int run = 0; run < Integer.getInteger("runs", 2); run++) report("processes" + run, Processes::run);
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    static void serve() throws Exception {
        String topic = System.getProperty("topic");
        Mq mq = Mq.open(Path.of(System.getProperty("dir")), Integer.getInteger("namesrvPort"), Integer.getInteger("brokerPort"));
        if (mq.broker.getTopicConfigManager().selectTopicConfig(topic) == null) mq.topic(topic, QUEUES, Map.of("+cleanup.policy", "COMPACTION"));
        CountDownLatch done = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            mq.stop();
            try {
                mq.errors();
            } catch (IOException e) {
                System.out.println(e);
            }
            System.out.println("STOPPED scratch=" + scratchOf(mq));
            System.out.flush();
            done.countDown();
        }));
        System.out.println("READY");
        System.out.flush();
        done.await();
    }

    static String scratchOf(Mq mq) {
        try {
            return mq.scratch();
        } catch (IOException e) {
            return e.toString();
        }
    }

    static final Set<String> errors = new LinkedHashSet<>();
    static final List<String> scratch = new ArrayList<>();
    static final List<String> tail = new ArrayList<>();

    static void up(String topic) throws Exception {
        List<String> command = new ArrayList<>(List.of(System.getProperty("java.home") + "/bin/java",
                "--add-exports=java.base/sun.nio.ch=ALL-UNNAMED", "--add-opens=java.base/java.nio=ALL-UNNAMED",
                "--add-opens=java.base/java.lang=ALL-UNNAMED", "-Dlogback.configurationFile=none", "-Dserve=true", "-DcompactEvery=3000",
                "-Dtopic=" + topic, "-Ddir=" + dir, "-DnamesrvPort=" + namesrvPort, "-DbrokerPort=" + brokerPort,
                "-cp", System.getProperty("java.class.path"), "com.example.Processes"));
        server = new ProcessBuilder(command).redirectErrorStream(true).start();
        out = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.ISO_8859_1));
        CompletableFuture<Void> ready = new CompletableFuture<>();
        BufferedReader reader = out;
        Thread t = new Thread(() -> reader.lines().forEach(line -> {
            synchronized (errors) {
                tail.add(line);
                if (tail.size() > 30) tail.remove(0);
            }
            if (line.equals("READY")) ready.complete(null);
            else if (line.startsWith("LOG ") && (line.contains("compaction") || line.contains("IllegalArg"))) {
                synchronized (errors) {
                    errors.add(line.replaceAll("[0-9]+", "N").replaceFirst("N-N-N N:N:N ", ""));
                }
            } else if (line.startsWith("STOPPED")) {
                synchronized (errors) {
                    scratch.add(line.substring(8));
                }
            }
        }));
        t.setDaemon(true);
        t.start();
        try {
            ready.get(120, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            synchronized (errors) {
                tail.forEach(l -> System.out.println("child: " + l));
            }
            server.destroyForcibly();
            throw e;
        }
    }

    static void down() throws Exception {
        server.toHandle().destroy(); // SIGTERM: the shutdown hook runs, as under mqshutdown. Process.destroy would close the pipe
        if (!server.waitFor(90, TimeUnit.SECONDS)) {
            server.destroyForcibly();
            throw new IllegalStateException("broker did not stop");
        }
        pause(1_000);
    }

    static String run(String name) throws Exception {
        dir = Files.createTempDirectory("rocketmq");
        namesrvPort = Mq.free();
        brokerPort = Mq.freePair();
        synchronized (errors) {
            errors.clear();
            scratch.clear();
        }
        System.setProperty(org.apache.rocketmq.remoting.protocol.RemotingCommand.REMOTING_VERSION_KEY,
                Integer.toString(org.apache.rocketmq.common.MQVersion.CURRENT_VERSION));
        up(name);
        String namesrv = "127.0.0.1:" + namesrvPort;
        DefaultMQProducer p = new DefaultMQProducer("p-" + name);
        p.setNamesrvAddr(namesrv);
        p.start();
        Map<String, Long> acked = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong sends = new AtomicLong();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int n = 0; n < 8; n++) {
            int t = n;
            fs.add(pool.submit(() -> Compact.write(p, name, t, acked, sends, stop)));
        }
        for (int i = 0; i < 4; i++) {
            pause(10_000);
            down();
            pause(1_000);
            up(name);
        }
        stop.set(true);
        for (Future<?> f : fs) f.get();
        pause(12_000);
        String result;
        try {
            result = "acknowledged sends=" + sends + " " + Compact.read(namesrv, name, acked, "r1");
        } catch (Exception e) {
            synchronized (errors) {
                System.out.println("RESULT " + name + " read failed; broker alive=" + server.isAlive() + (server.isAlive() ? "" : " exit=" + server.exitValue()) + " scratch=" + scratch);
                errors.stream().limit(8).forEach(l -> System.out.println("RESULT " + name + " " + l));
                tail.forEach(l -> System.out.println("child: " + l));
            }
            server.destroyForcibly();
            throw e;
        }
        System.out.println("RESULT " + name + " before the last restart: " + result);
        down();
        up(name);
        pause(15_000);
        result += " | after one more restart " + Compact.read(namesrv, name, acked, "r2");
        down();
        p.shutdown();
        pool.shutdown();
        synchronized (errors) {
            System.out.println("RESULT " + name + " scratch folders at each stop: " + scratch);
            errors.stream().limit(8).forEach(e -> System.out.println("RESULT " + name + " " + e));
        }
        return result + " store=" + dir;
    }
}
