package com.example;

import java.io.File;
import java.nio.file.*;
import java.util.concurrent.*;
import org.cojen.tupl.*;

/** Copies the files of a database left by Bank into a new directory and opens the copy, with 30 seconds to return. */
public final class Reopen {
    public static void main(String[] args) throws Exception {
        Path from = Path.of(args[0]), copy = Files.createTempDirectory("tuplcopy");
        for (File f : from.toFile().listFiles((d, name) -> name.startsWith("db."))) {
            if (!f.getName().equals("db.lock")) Files.copy(f.toPath(), copy.resolve(f.getName()));
        }
        var config = Accounts.config(copy.resolve("db").toFile(), DurabilityMode.NO_FLUSH);
        int replicaThreads = Integer.getInteger("replicaThreads", Integer.MIN_VALUE);
        if (replicaThreads != Integer.MIN_VALUE) config.maxReplicaThreads(replicaThreads);
        if (Boolean.getBoolean("debug")) {
            // prints the redo log without applying it
            config.debugOpen(System.out, java.util.Map.of("traceRedo", true));
            System.exit(0);
        }
        var opened = new CompletableFuture<String>();
        long start = System.nanoTime();
        var opener = new Thread(() -> {
            try (Database db = Database.open(config)) {
                opened.complete(Accounts.check(db));
            } catch (Throwable e) {
                opened.complete("threw " + e);
            }
        });
        opener.setDaemon(true);
        opener.start();
        String result;
        try {
            result = "opened: " + opened.get(Integer.getInteger("wait", 30), TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            result = "open() had not returned after " + Integer.getInteger("wait", 30) + " s, at " + java.util.Arrays.stream(opener.getStackTrace())
                    .filter(f -> f.getClassName().startsWith("org.cojen.tupl.core")).limit(3)
                    .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName()).toList();
        }
        System.out.println("RESULT " + result + " (" + (System.nanoTime() - start) / 1_000_000 + " ms, replicaThreads="
                + (replicaThreads == Integer.MIN_VALUE ? "default" : replicaThreads) + ")");
        System.exit(0);
    }
}
