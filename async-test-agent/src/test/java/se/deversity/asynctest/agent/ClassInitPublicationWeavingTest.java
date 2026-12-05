package se.deversity.asynctest.agent;

import com.example.agentfixture.ClinitSettings;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Writes made by a static initializer, and by the methods it calls, are not a race (#1616).
 *
 * <p>The JVM runs a class's static initializer once, on one thread, and makes every other thread
 * that uses the class wait until it has finished. So what the initializer wrote is visible to
 * them, though the library sees no lock and no happens-before edge. Lucene's {@code StringField}
 * sets up two {@code FieldType} objects this way, and {@code AtomicityValidator} reported their
 * {@code omitNorms} and {@code frozen} fields as raced.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class ClassInitPublicationWeavingTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    void settingsSetUpByAStaticInitializerAreNotRaced() throws InterruptedException {
        boolean[] seen = new boolean[2];
        List<String> findings = findings(
                () -> ClinitSettings.Holder.TYPE.omitNorms(),
                () -> {
                    seen[0] = ClinitSettings.Holder.TYPE.omitNorms();
                    seen[1] = ClinitSettings.Holder.TYPE.frozen();
                });

        assertTrue(seen[0] && seen[1], "the reader saw the initializer's writes, or nothing was measured");
        assertTrue(findings.stream().noneMatch(f -> f.contains("ClinitSettings")),
                "the first thread ran Holder's static initializer, which set the fields; the JVM "
                        + "made the other thread wait for it to finish. Findings were: " + findings);
    }

    @Test
    void theSameSettingsSetUpByAWorkerAreStillRaced() throws InterruptedException {
        ClinitSettings settings = new ClinitSettings();
        boolean[] seen = new boolean[2];
        List<String> findings = findings(
                () -> {
                    settings.setOmitNorms(true);
                    settings.freeze();
                },
                () -> {
                    seen[0] = settings.omitNorms();
                    seen[1] = settings.frozen();
                });

        assertTrue(seen[0] && seen[1], "the reader saw the writes, or nothing was measured");
        assertTrue(findings.stream().anyMatch(f -> f.contains("ClinitSettings")),
                "set up by an ordinary method on one thread and read on another with nothing "
                        + "between them, the same fields are a finding. Findings were: " + findings);
    }

    /** Runs the writer to completion, then the reader, on two workers the model does not order. */
    private static List<String> findings(Runnable writer, Runnable reader) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            CountDownLatch written = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    writer.run();
                } finally {
                    written.countDown();
                    done.countDown();
                }
            }, "settings-writer").start();
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    assertTrue(written.await(10, TimeUnit.SECONDS), "the writer never finished");
                    reader.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "settings-reader").start();
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        assertFalse(validator.analyzeAtomicity() == null, "no report");
        return Arrays.stream(validator.analyzeAtomicity().toString().split("\\R"))
                .filter(line -> line.startsWith("  - "))
                .toList();
    }
}
