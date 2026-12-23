package com.example.agentfixture;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;

/**
 * A model cache and a counter kept in files, used by two threads (#2034, #1975). A barrier between
 * the check and the write makes the bad order happen every time. It records nothing: the woven
 * {@code Files} and {@code java.io} calls are the only feed.
 */
public final class ModelFiles {

    private static final Object LOCK = new Object();

    private ModelFiles() {
    }

    /** One step of a caller, which may fail. */
    private interface Step {
        void run() throws IOException, InterruptedException, BrokenBarrierException;
    }

    /** The bug: both threads find no model and both copy it into place. */
    public static void downloadedTwice() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("models");
        Path model = dir.resolve("model.bin");
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        onTwoThreads(() -> {
            if (!Files.exists(model)) {
                bothChecked.await();
                Files.copy(new ByteArrayInputStream(new byte[8]), model, StandardCopyOption.REPLACE_EXISTING);
            }
        });
        delete(model, dir);
    }

    /** The bug: both threads read the counter, and one of the two increments is lost. */
    public static void countedOnce() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("counter");
        Path counter = Files.writeString(dir.resolve("counter.txt"), "0");
        CyclicBarrier bothRead = new CyclicBarrier(2);
        onTwoThreads(() -> {
            int count = Integer.parseInt(Files.readString(counter, StandardCharsets.UTF_8));
            bothRead.await();
            Files.writeString(counter, Integer.toString(count + 1));
        });
        delete(counter, dir);
    }

    /** Correct: the check and the write under one lock. */
    public static void downloadedOnce() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("models");
        Path model = dir.resolve("model.bin");
        onTwoThreads(() -> {
            synchronized (LOCK) {
                if (!Files.exists(model)) {
                    Files.copy(new ByteArrayInputStream(new byte[8]), model, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        });
        delete(model, dir);
    }

    /** Correct: the read and the write back under one lock. */
    public static void countedTwice() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("counter");
        Path counter = Files.writeString(dir.resolve("counter.txt"), "0");
        onTwoThreads(() -> {
            synchronized (LOCK) {
                int count = Integer.parseInt(Files.readString(counter, StandardCharsets.UTF_8));
                Files.writeString(counter, Integer.toString(count + 1));
            }
        });
        if (!"2".equals(Files.readString(counter))) {
            throw new IllegalStateException("the lock keeps both increments");
        }
        delete(counter, dir);
    }

    /** The same bug in {@code java.io} (#2238): both threads find no model and both open a stream on it. */
    public static void streamedTwice() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("models");
        File model = new File(dir.toFile(), "streamed.bin");
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        onTwoThreads(() -> {
            if (!model.exists()) {
                bothChecked.await();
                try (OutputStream out = new FileOutputStream(model)) {
                    out.write(new byte[8]);
                }
            }
        });
        delete(model.toPath(), dir);
    }

    /** The same lost increment read and written through {@code java.io} (#2238). */
    public static void streamCountedOnce() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("counter");
        Path counter = Files.writeString(dir.resolve("tally.txt"), "0");
        CyclicBarrier bothRead = new CyclicBarrier(2);
        onTwoThreads(() -> {
            int count = countIn(counter);
            bothRead.await();
            store(counter, count + 1);
        });
        delete(counter, dir);
    }

    /** Correct: {@link #streamedTwice} and {@link #streamCountedOnce} with one lock over each pair. */
    public static void streamedUnderOneLock() throws IOException, InterruptedException {
        Path dir = Files.createTempDirectory("counter");
        Path counter = Files.writeString(dir.resolve("tally.txt"), "0");
        File model = new File(dir.toFile(), "streamed.bin");
        onTwoThreads(() -> {
            synchronized (LOCK) {
                if (!model.exists()) {
                    try (OutputStream out = new FileOutputStream(model)) {
                        out.write(new byte[8]);
                    }
                }
                store(counter, countIn(counter) + 1);
            }
        });
        if (countIn(counter) != 2) {
            throw new IllegalStateException("the lock keeps both increments");
        }
        Files.deleteIfExists(model.toPath());
        delete(counter, dir);
    }

    private static int countIn(Path counter) throws IOException {
        try (BufferedReader in = new BufferedReader(new FileReader(counter.toString(), StandardCharsets.UTF_8))) {
            return Integer.parseInt(in.readLine());
        }
    }

    private static void store(Path counter, int count) throws IOException {
        try (FileWriter out = new FileWriter(counter.toFile(), StandardCharsets.UTF_8, false)) {
            out.write(Integer.toString(count));
        }
    }

    private static void onTwoThreads(Step step) throws InterruptedException {
        Runnable body = () -> {
            try {
                step.run();
            } catch (IOException | BrokenBarrierException e) {
                // Two copies at once may fail on one of them, which is one way the bug shows.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        Thread one = new Thread(body);
        Thread two = new Thread(body);
        one.start();
        two.start();
        one.join();
        two.join();
    }

    private static void delete(Path file, Path dir) throws IOException {
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir);
    }
}
