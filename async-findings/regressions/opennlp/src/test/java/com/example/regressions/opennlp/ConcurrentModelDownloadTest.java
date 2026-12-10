package com.example.regressions.opennlp;

// caught-by #2031: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import com.sun.net.httpserver.HttpServer;
import opennlp.tools.sentdetect.SentenceDetectorME;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.opennlp.Runs.causeChain;
import static com.example.regressions.opennlp.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache OpenNLP 3.0.0 {@code opennlp-tools}: {@code DownloadUtil.downloadModel}, reached by
 * {@code new SentenceDetectorME("en")}, writes the model under its final name from the first byte and
 * checks its SHA-512 only after the last, so a second caller that arrives during the download takes
 * the half-written file for a cached model and fails (async-findings report 150, #2031): with
 * {@code IllegalStateException: SHA512 checksum validation failed}, or with
 * {@code FileAlreadyExistsException} on another interleaving. The report saw it in 4 of 4 runs of two
 * callers 150 ms apart.
 *
 * <p>The invariant: two callers asking for the same model from a healthy server both get it. A
 * loopback HTTP server stands in for the model host ({@code OPENNLP_DOWNLOAD_BASE_URL}, a documented
 * system property), serving the 20,061-byte English sentence model of
 * {@code opennlp-models-sentdetect-en} 1.3.0 in 1 KB pieces 20 ms apart; the real host is never
 * contacted. Each round gets a fresh download folder under {@code target/}, and of its 2 workers the
 * second asks 150 ms after the first. The twin makes the same two calls under one lock, and both load
 * the model and split two sentences.
 */
class ConcurrentModelDownloadTest {

    private static final String MODEL = "opennlp-en-ud-ewt-sentence-1.3-2.5.4.bin";
    private static final int THREADS = 2;
    private static final int CHUNK = 1024;
    private static final long CHUNK_PAUSE_MS = 20;
    private static final long SECOND_CALLER_DELAY_MS = 150;

    private static HttpServer server;
    private static ExecutorService serverThreads;

    @BeforeAll
    static void start() throws Exception {
        byte[] model;
        try (InputStream in = ConcurrentModelDownloadTest.class.getClassLoader().getResourceAsStream(MODEL)) {
            model = in.readAllBytes();
        }
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(model));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        server.createContext("/opennlp/models/ud-models-1.3/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] small = null;
            if (path.endsWith("/")) {
                small = ("<html><a href=\"" + MODEL + "\">" + MODEL + "</a></html>").getBytes(StandardCharsets.UTF_8);
            } else if (path.endsWith(".sha512")) {
                small = (sha + "  " + MODEL + "\n").getBytes(StandardCharsets.UTF_8);
            }
            if (small != null) {
                exchange.sendResponseHeaders(200, small.length);
                exchange.getResponseBody().write(small);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, model.length);
            OutputStream out = exchange.getResponseBody();
            try {
                for (int i = 0; i < model.length; i += CHUNK) {
                    out.write(model, i, Math.min(CHUNK, model.length - i));
                    out.flush();
                    Thread.sleep(CHUNK_PAUSE_MS);
                }
            } catch (IOException | InterruptedException e) {
                // the client went away
            }
            exchange.close();
        });
        server.start();
        System.setProperty("OPENNLP_DOWNLOAD_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/opennlp/");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
        serverThreads.shutdownNow();
        System.clearProperty("OPENNLP_DOWNLOAD_BASE_URL");
        System.clearProperty("OPENNLP_DOWNLOAD_HOME");
    }

    private static int run(boolean serialized, int rounds) throws Throwable {
        Path homes = Path.of("target", "opennlp-home", (serialized ? "serialized-" : "racing-") + System.nanoTime()).toAbsolutePath();
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger loaded = new AtomicInteger();
        Map<Integer, Path> roundHomes = new ConcurrentHashMap<>();
        Object lock = new Object();
        Usefulness.run(config(THREADS, rounds).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / THREADS;
            roundHomes.computeIfAbsent(round, key -> {
                Path home = homes.resolve("round-" + key);
                System.setProperty("OPENNLP_DOWNLOAD_HOME", home.toString());
                return home;
            });
            Usefulness.meet();
            if (body % THREADS == 1) {
                Thread.sleep(SECOND_CALLER_DELAY_MS);
            }
            SentenceDetectorME detector;
            try {
                if (serialized) {
                    synchronized (lock) {
                        detector = new SentenceDetectorME("en");
                    }
                } else {
                    detector = new SentenceDetectorME("en");
                }
            } catch (Exception e) {
                throw new AssertionError("round " + round + ": a caller could not load the sentence model while another caller"
                        + " downloaded it from a healthy server: " + e, e);
            }
            int sentences = detector.sentDetect("The model loaded. It splits text.").length;
            if (sentences != 2) {
                throw new AssertionError("round " + round + ": the loaded model found " + sentences + " sentences, not 2");
            }
            loaded.incrementAndGet();
        });
        return loaded.get();
    }

    @Test
    @Tag("async-finding-2031")
    void aSecondCallerDuringTheDownloadFails() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 5));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("a caller could not load the sentence model while another caller downloaded it from a healthy server")
                && (chain.contains("SHA512 checksum validation failed") || chain.contains("FileAlreadyExistsException")), chain);
    }

    @Test
    void callersUnderOneLockBothLoadTheModel() throws Throwable {
        int rounds = 3;
        assertEquals(rounds * THREADS, run(true, rounds));
    }
}
