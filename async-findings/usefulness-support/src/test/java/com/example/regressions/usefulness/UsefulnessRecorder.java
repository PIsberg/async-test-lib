package com.example.regressions.usefulness;

import org.junit.jupiter.api.extension.BeforeTestExecutionCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/**
 * Writes one row per test method for the usefulness comparison (#2083), in the format corpus-eval's
 * {@code UsefulnessComparison run} writes: class, method, finding ({@code @Tag("async-finding-N")},
 * or {@code twin}), PASS or FAIL, milliseconds, bodies until the first failure, and the first line
 * of what failed it or of what the first body threw.
 *
 * <p>Off unless the comparison asks for it: JUnit loads it only with
 * {@code -Djunit.jupiter.extensions.autodetection.enabled=true} (the services file in
 * {@code usefulness-support/src/test/resources}), and it writes only with {@code -D}{@value #OUT}
 * naming the file. Rows are appended, so the forks of one build share one file.
 */
public final class UsefulnessRecorder implements BeforeTestExecutionCallback, TestWatcher {

    /** The system property naming the file rows are appended to. */
    public static final String OUT = "asyncfindings.out";
    private static final String TAG = "async-finding-";
    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(UsefulnessRecorder.class);

    @Override
    public void beforeTestExecution(ExtensionContext context) {
        Usefulness.resetCount();
        context.getStore(NS).put("start", System.nanoTime());
    }

    @Override
    public void testSuccessful(ExtensionContext context) {
        write(context, "PASS", Usefulness.firstThrow());
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        write(context, "FAIL", String.valueOf(cause).lines().findFirst().orElse(""));
    }

    @Override
    public void testAborted(ExtensionContext context, Throwable cause) {
        write(context, "FAIL", "aborted: " + String.valueOf(cause).lines().findFirst().orElse(""));
    }

    @Override
    public void testDisabled(ExtensionContext context, Optional<String> reason) {
        // a disabled test ran nothing, so it has no row
    }

    private static synchronized void write(ExtensionContext context, String outcome, String why) {
        String out = System.getProperty(OUT);
        if (out == null) {
            return;
        }
        Long start = context.getStore(NS).get("start", Long.class);
        long ms = start == null ? 0 : (System.nanoTime() - start) / 1_000_000;
        String finding = context.getTags().stream().filter(t -> t.startsWith(TAG))
                .map(t -> t.substring(TAG.length())).findFirst().orElse("twin");
        String reason = why.replace('\t', ' ');
        String row = String.join("\t", context.getRequiredTestClass().getSimpleName(),
                context.getRequiredTestMethod().getName(), finding, outcome, Long.toString(ms),
                Long.toString(Usefulness.bodiesToFailure()), reason.length() > 200 ? reason.substring(0, 200) : reason);
        Path file = Path.of(out);
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            String header = Files.exists(file) ? "" : "# mode=" + Usefulness.MODE + " jdk="
                    + System.getProperty("java.version") + " cores=" + Runtime.getRuntime().availableProcessors()
                    + " os=" + System.getProperty("os.name") + "\n";
            Files.writeString(file, header + row + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException("could not record " + row, e);
        }
    }
}
