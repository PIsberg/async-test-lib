package com.example;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.apache.maven.api.annotations.Nonnull;
import org.eclipse.aether.*;
import org.eclipse.aether.artifact.*;
import org.eclipse.aether.repository.*;
import org.eclipse.aether.resolution.*;
import org.eclipse.aether.supplier.RepositorySystemSupplier;

/**
 * Builds a file:// remote repository of N artifacts, then many threads (each its own session on one fresh shared
 * local repository, as parallel builds do) resolve all of them. Every resolved file must equal the published bytes.
 * {@code -Dthreads=16 -Dartifacts=40 -Drounds=5}
 */
public final class Resolve {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), n = Integer.getInteger("artifacts", 40), rounds = Integer.getInteger("rounds", 5);
        var work = Files.createTempDirectory("mr");
        var remote = work.resolve("remote");
        var want = new HashMap<String, byte[]>();
        for (int i = 0; i < n; i++) {
            var dir = remote.resolve("g/a" + i + "/1.0");
            Files.createDirectories(dir);
            var jar = new byte[2000 + i * 37]; new Random(i).nextBytes(jar);
            Files.write(dir.resolve("a" + i + "-1.0.jar"), jar);
            Files.writeString(dir.resolve("a" + i + "-1.0.pom"), "<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>a" + i + "</artifactId><version>1.0</version></project>");
            want.put("g:a" + i + ":jar:1.0", jar);
        }
        var system = new RepositorySystemSupplier().get();
        var totalOk = new LongAdder(); var wrong = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        for (int round = 0; round < rounds; round++) {
            var local = work.resolve("local" + round);
            var pool = Executors.newFixedThreadPool(threads);
            var start = new CountDownLatch(1); var done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final int id = t;
                pool.execute(() -> {
                    try {
                        var session = new org.eclipse.aether.DefaultRepositorySystemSession();
                        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session, new LocalRepository(local.toFile())));
                        session.setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
                        var repo = new RemoteRepository.Builder("r", "default", remote.toUri().toString()).build();
                        start.await();
                        for (int k = 0; k < n; k++) {
                            int i = (id + k) % n;
                            var req = new ArtifactRequest(new DefaultArtifact("g:a" + i + ":jar:1.0"), List.of(repo), null);
                            var res = system.resolveArtifact(session, req);
                            var got = Files.readAllBytes(res.getArtifact().getPath());
                            if (Arrays.equals(got, want.get("g:a" + i + ":jar:1.0"))) totalOk.increment(); else wrong.increment();
                        }
                    } catch (Throwable e) {
                        var m = String.valueOf(e.getMessage()).split("\n")[0];
                        errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (m.length() > 120 ? m.substring(0, 120) : m), x -> new LongAdder()).increment();
                    } finally { done.countDown(); }
                });
            }
            start.countDown();
            done.await(120, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + n + " artifacts x " + rounds + " fresh local repos: correct " + totalOk + ", wrong bytes " + wrong + ", threads ended by exception " + err);
        System.exit(0);
    }
}
