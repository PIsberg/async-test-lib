package com.example;

import java.nio.file.*;
import java.util.concurrent.atomic.*;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.deployment.DeployRequest;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** Eight workers deploy one version each of one artifact into a fresh file:// repository per round; listed versions counted at the next round. */
class DeployTest {
    static final RepositorySystem system = new RepositorySystemSupplier().get();
    static final AtomicLong rounds = new AtomicLong(), listed = new AtomicLong(), failures = new AtomicLong();
    static Path work, remote, local;
    static final AtomicInteger next = new AtomicInteger();

    @BeforeEachInvocation
    void fresh() throws Exception {
        if (remote != null) {
            Path md = remote.resolve("g/a/maven-metadata.xml");
            String text = Files.exists(md) ? Files.readString(md) : "";
            for (int t = 0; t < 8; t++) if (text.contains("<version>1." + t + "</version>")) listed.incrementAndGet();
            rounds.incrementAndGet();
        }
        work = Files.createTempDirectory("dt");
        remote = work.resolve("remote");
        local = work.resolve("local");
        next.set(0);
    }

    @AsyncTest(threads = 8, invocations = 120, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void deploy() throws Exception {
        int id = next.getAndIncrement() % 8;
        var f = Files.createTempFile(work, "f", ".jar");
        Files.writeString(f, "v" + id);
        var session = new DefaultRepositorySystemSession();
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session, new LocalRepository(local.toFile())));
        var req = new DeployRequest();
        req.addArtifact(new DefaultArtifact("g", "a", "", "jar", "1." + id).setFile(f.toFile()));
        req.setRepository(new RemoteRepository.Builder("r", "default", remote.toUri().toString()).build());
        try { system.deploy(session, req); } catch (Exception e) { failures.incrementAndGet(); }
    }

    @AfterAll
    static void report() { System.out.println("RESULT rounds checked=" + rounds + " versions listed=" + listed + " of " + rounds.get() * 8 + " deploy exceptions=" + failures); }
}
