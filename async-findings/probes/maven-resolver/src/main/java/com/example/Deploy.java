package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.deployment.DeployRequest;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.supplier.RepositorySystemSupplier;

/** Threads deploy different versions of one artifact into one file:// repository; maven-metadata.xml must list every version. */
public final class Deploy {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), rounds = Integer.getInteger("rounds", 5);
        var system = new RepositorySystemSupplier().get();
        var work = Files.createTempDirectory("mrd");
        var missing = new LongAdder(); var listed = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        for (int round = 0; round < rounds; round++) {
            var remote = work.resolve("remote" + round);
            var pool = Executors.newFixedThreadPool(threads);
            var start = new CountDownLatch(1); var done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final int id = t; final int r = round;
                pool.execute(() -> {
                    try {
                        var f = work.resolve("f" + r + "-" + id + ".jar"); Files.writeString(f, "v" + id);
                        var session = new DefaultRepositorySystemSession();
                        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session, new LocalRepository(work.resolve(Boolean.getBoolean("sharedLocal") ? "l" + r : "l" + r + "-" + id).toFile())));
                        if (System.getProperty("factory") != null) session.setConfigProperty("aether.syncContext.named.factory", System.getProperty("factory"));
                        if (System.getProperty("mapper") != null) session.setConfigProperty("aether.syncContext.named.nameMapper", System.getProperty("mapper"));
                        var req = new DeployRequest();
                        req.addArtifact(new DefaultArtifact("g", "a", "", "jar", "1." + id).setFile(f.toFile()));
                        req.setRepository(new RemoteRepository.Builder("r", "default", remote.toUri().toString()).build());
                        start.await();
                        if (Boolean.getBoolean("serial")) { synchronized (Deploy.class) { system.deploy(session, req); } } else system.deploy(session, req);
                    } catch (Throwable e) {
                        var m = String.valueOf(e.getMessage()).split("\n")[0];
                        errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (m.length() > 100 ? m.substring(0, 100) : m), x -> new LongAdder()).increment();
                    } finally { done.countDown(); }
                });
            }
            start.countDown(); done.await(120, TimeUnit.SECONDS); pool.shutdownNow();
            var md = remote.resolve("g/a/maven-metadata.xml");
            String text = Files.exists(md) ? Files.readString(md) : "";
            for (int t = 0; t < threads; t++) if (text.contains("<version>1." + t + "</version>")) listed.increment(); else missing.increment();
        }
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " concurrent deploys x " + rounds + " repos: versions listed in maven-metadata.xml " + listed + ", missing " + missing + ", exceptions " + err);
        System.exit(0);
    }
}
