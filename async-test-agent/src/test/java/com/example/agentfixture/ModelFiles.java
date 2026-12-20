package com.example.agentfixture;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;

/**
 * A model cache and a counter kept in files, used by two threads (#2034, #1975). A barrier between
 * the check and the write makes the bad order happen every time. It records nothing: the woven
 * {@code Files} calls are the only feed.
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
