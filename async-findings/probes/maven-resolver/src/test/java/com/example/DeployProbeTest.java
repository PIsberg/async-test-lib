package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.deployment.DeployRequest;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round, eight threads deploy versions 1.0 to 1.7 of one artifact, each with its own session on one local
 * repository, to a fresh file:// repository; afterwards maven-metadata.xml must list all eight. Fails on 2.0.26.
 */
class DeployProbeTest {
    static final RepositorySystem system = new RepositorySystemSupplier().get();
    static final AtomicInteger next = new AtomicInteger();
    static final LongAdder rounds = new LongAdder(), missing = new LongAdder(), failures = new LongAdder();
    static Path work, remote, local;

    @BeforeEachInvocation
    void freshRepository() throws Exception {
        work = Files.createTempDirectory("deploy");
        remote = work.resolve("remote");
        local = work.resolve("local");
        next.set(0);
    }

    @AsyncTest(threads = 8, invocations = 30, timeoutMs = 250_000, useVirtualThreads = false)
    void deployOneVersionEach() throws Exception {
        int id = next.getAndIncrement() % 8;
        Path jar = Files.createTempFile(work, "a", ".jar");
        Files.writeString(jar, "v" + id);
        var session = new DefaultRepositorySystemSession();
        session.setLocalRepositoryManager(system.newLocalRepositoryManager(session,
                new LocalRepository(local.toFile())));
        var request = new DeployRequest();
        request.addArtifact(new DefaultArtifact("g", "a", "", "jar", "1." + id).setFile(jar.toFile()));
        request.setRepository(new RemoteRepository.Builder("r", "default", remote.toUri().toString()).build());
        try {
            system.deploy(session, request);
        } catch (Exception e) {
            failures.increment();
        }
    }

    @AfterEachInvocation
    void everyVersionIsListed() throws Exception {
        Path metadata = remote.resolve("g/a/maven-metadata.xml");
        String text = Files.exists(metadata) ? Files.readString(metadata) : "";
        for (int v = 0; v < 8; v++) if (!text.contains("<version>1." + v + "</version>")) missing.increment();
        rounds.increment();
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds + " versions deployed=" + rounds.sum() * 8 + " missing from maven-metadata.xml=" + missing + " deploy exceptions=" + failures);
        assertEquals(0, missing.sum(), "deployed versions missing from maven-metadata.xml");
        assertEquals(0, failures.sum(), "deploys that threw");
    }
}
