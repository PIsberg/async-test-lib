package com.example.corpus;

// caught-by #1874: DETECTOR InterruptMonitor
// caught-by #1878: DETECTOR InterruptMonitor
// caught-by #1881: DETECTOR InterruptMonitor
// caught-by #1889: DETECTOR InterruptMonitor
// caught-by #1891: DETECTOR InterruptMonitor

import io.netty.util.HashedWheelTimer;
import org.HdrHistogram.Recorder;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.future.DefaultAuthFuture;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.EnumSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.example.corpus.LibraryDefectRuns.config;
import static com.example.corpus.LibraryDefectRuns.interruptFindingNames;
import static com.example.corpus.LibraryDefectRuns.interruptFindings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Five libraries whose methods catch {@link InterruptedException} and drop it, each found by the
 * interrupt detectors (FACT) during the async-findings hunt and confirmed by a plain repro:
 *
 * <ul>
 *   <li>HdrHistogram 2.2.2 {@code WriterReaderPhaser.flipPhase} (report 05, #1874)</li>
 *   <li>Eclipse Collections 13.0.0 {@code ConcurrentHashMap} resize,
 *       {@code ResizeContainer.waitForAllResizers} (report 12, #1878)</li>
 *   <li>Netty 4.2.21 {@code HashedWheelTimer.start} (report 19, #1881)</li>
 *   <li>Apache MINA SSHD 2.20.1 {@code AbstractClientChannel.waitFor} and
 *       {@code DefaultSshFuture.await0} under {@code awaitUninterruptibly} (report 45, #1889)</li>
 *   <li>Flyway 13.13.0 {@code DbSchemas.create} and the schema history's creation retry
 *       (report 51, #1891)</li>
 * </ul>
 *
 * <p>The agent reports such a handler when its method runs, so each test drives the library the
 * way the probe did and asserts that a finding names the method. Each twin does the same job
 * with JDK code that has no such handler, and must draw no interrupt finding at all: the
 * detectors are not just reporting every thread that runs.
 */
class InterruptSwallowingLibraryDefectTest {

    @Test
    @Tag("async-finding-1874")
    void hdrHistogramFlipPhaseIsReported() throws Throwable {
        Recorder recorder = new Recorder(2);
        Object drain = new Object();
        AsyncFindings findings = LibraryDefectRuns.run(config(6, 40).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
            recorder.recordValue(random.nextLong(1, 1_000_000L));
            if (random.nextInt(4) == 0) {
                synchronized (drain) {
                    recorder.getIntervalHistogram(); // flips the phase with a positive yield
                }
            }
        });
        assertTrue(interruptFindingNames(findings, "WriterReaderPhaser.flipPhase"),
                "no interrupt finding names WriterReaderPhaser.flipPhase: " + interruptFindings(findings));
    }

    @Test
    @Tag("async-finding-1878")
    void eclipseCollectionsResizeIsReported() throws Throwable {
        AtomicReference<org.eclipse.collections.impl.map.mutable.ConcurrentHashMap<Integer, Integer>> map =
                new AtomicReference<>(org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(2));
        AtomicInteger keys = new AtomicInteger();
        AsyncFindings findings = LibraryDefectRuns.run(config(6, 40).build(),
                () -> growTogether(map, keys, () -> org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(2)));
        assertTrue(interruptFindingNames(findings, "waitForAllResizers"),
                "no interrupt finding names ResizeContainer.waitForAllResizers: " + interruptFindings(findings));
    }

    /** Every worker grows the same map; a large one is swapped for a small one, so resizes keep coming. */
    private static <M extends java.util.Map<Integer, Integer>> void growTogether(
            AtomicReference<M> map, AtomicInteger keys, java.util.function.Supplier<M> small) {
        M current = map.get();
        for (int i = 0; i < 2_000; i++) {
            current.put(keys.incrementAndGet(), i);
        }
        if (current.size() > 50_000) {
            map.compareAndSet(current, small.get());
        }
    }

    @Test
    @Tag("async-finding-1881")
    void nettyHashedWheelTimerStartIsReported() throws Throwable {
        HashedWheelTimer timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS, 64);
        try {
            AsyncFindings findings = LibraryDefectRuns.run(config(6, 20).build(),
                    () -> timer.newTimeout(t -> { }, 1, TimeUnit.MILLISECONDS));
            assertTrue(interruptFindingNames(findings, "HashedWheelTimer.start"),
                    "no interrupt finding names HashedWheelTimer.start: " + interruptFindings(findings));
        } finally {
            timer.stop();
        }
    }

    /** A command that never exits, so the channel it runs on stays open. */
    private static final class Silent implements Command {
        @Override public void setInputStream(InputStream in) { }
        @Override public void setOutputStream(OutputStream out) { }
        @Override public void setErrorStream(OutputStream err) { }
        @Override public void setExitCallback(ExitCallback callback) { }
        @Override public void start(ChannelSession channel, Environment env) { }
        @Override public void destroy(ChannelSession channel) { }
    }

    @Test
    @Tag("async-finding-1889")
    void sshdWaitsAreReported() throws Throwable {
        SshServer server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
        server.setPasswordAuthenticator((user, password, session) -> true);
        server.setCommandFactory((channel, command) -> new Silent());
        server.start();
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY); // not the developer's ~/.ssh/config
            client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER); // nor ~/.ssh/id_* keys
            client.start();
            try (ClientSession session = client.connect("u", "127.0.0.1", server.getPort()).verify(20_000).getSession()) {
                session.addPasswordIdentity("p");
                session.auth().verify(20_000);
                try (ClientChannel channel = session.createExecChannel("silent")) {
                    channel.open().verify(20_000);
                    AsyncFindings findings = LibraryDefectRuns.run(config(4, 10).build(), () -> {
                        channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), 1); // times out: the command never exits
                        new DefaultAuthFuture("never", null).awaitUninterruptibly(1);
                    });
                    assertTrue(interruptFindingNames(findings, "AbstractClientChannel.waitFor"),
                            "no interrupt finding names AbstractClientChannel.waitFor: " + interruptFindings(findings));
                    assertTrue(interruptFindingNames(findings, "DefaultSshFuture.await0"),
                            "no interrupt finding names DefaultSshFuture.await0: " + interruptFindings(findings));
                }
            }
        } finally {
            server.stop(true);
        }
    }

    private static final AtomicInteger FLYWAY_DATABASES = new AtomicInteger();

    @Test
    @Tag("async-finding-1891")
    void flywaySchemaCreationIsReported() throws Throwable {
        AsyncFindings findings = LibraryDefectRuns.run(config(4, 3).build(), () -> {
            String url = "jdbc:h2:mem:flyway" + FLYWAY_DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
            Flyway.configure().dataSource(url, "sa", "")
                    .schemas("LEDGER").locations("classpath:asyncfindings/flyway").load().migrate();
            try (java.sql.Connection c = java.sql.DriverManager.getConnection(url, "sa", "");
                    java.sql.Statement s = c.createStatement()) {
                s.execute("shutdown"); // drop the in-memory database
            }
        });
        assertTrue(interruptFindingNames(findings, "DbSchemas.create"),
                "no interrupt finding names DbSchemas.create: " + interruptFindings(findings));
    }

    /**
     * The waits of the SSHD and Flyway tests written on JDK code: a timed wait for a future that
     * never completes, and a retry that sleeps and puts the interrupt back. No interrupt finding.
     */
    @Test
    void theSameWaitsOnJdkClassesDrawNoInterruptFinding() throws Throwable {
        CompletableFuture<Void> never = new CompletableFuture<>();
        AsyncFindings findings = LibraryDefectRuns.run(config(4, 10).build(), () -> {
            try {
                never.get(1, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expected) {
                // the timed wait ran out, as the channel's did
            }
            retryOnce();
        });
        assertEquals(java.util.List.of(), interruptFindings(findings));
    }

    /** One retry pause written the right way: an interrupt ends it and stays set. */
    private static void retryOnce() {
        try {
            Thread.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The same three jobs on JDK classes: a sum under a lock, a map growing, a scheduled task. */
    @Test
    void theSameJobsOnJdkClassesDrawNoInterruptFinding() throws Throwable {
        AtomicReference<ConcurrentHashMap<Integer, Integer>> map = new AtomicReference<>(new ConcurrentHashMap<>(2));
        AtomicInteger keys = new AtomicInteger();
        ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1);
        Object drain = new Object();
        long[] sum = new long[1];
        try {
            AsyncFindings findings = LibraryDefectRuns.run(config(6, 20).build(), () -> {
                java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
                synchronized (drain) {
                    sum[0] += random.nextLong(1, 1_000_000L);
                }
                growTogether(map, keys, () -> new ConcurrentHashMap<>(2));
                timer.schedule(() -> { }, 1, TimeUnit.MILLISECONDS);
            });
            assertEquals(java.util.List.of(), interruptFindings(findings));
        } finally {
            timer.shutdownNow();
        }
    }
}
