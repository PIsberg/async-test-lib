package com.example.regressions.usefulness;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Writes one row per test method for the usefulness comparison (#2083), in the format corpus-eval's
 * {@code UsefulnessComparison run} writes: class, method, finding ({@code @Tag("async-finding-N")},
 * or {@code twin}), PASS, FAIL, SKIP or ERROR, milliseconds, bodies until the first failure, and the first
 * line of what failed it or of what the first body threw.
 *
 * <p>Off unless the comparison asks for it: JUnit loads it only with
 * {@code -Djunit.jupiter.extensions.autodetection.enabled=true} (the services file in
 * {@code usefulness-support/src/test/resources}), and it writes only with {@code -D}{@value #OUT}
 * naming the file. Rows are appended, so the forks of one build share one file. A test disabled or
 * aborted where it runs is SKIP, not a miss; a class whose {@code @BeforeAll} failed gets an ERROR
 * row for every test method it never ran (SKIP when an assumption aborted it), which the page lists
 * and does not count as a run: the test checked nothing. A test tagged {@code recorded-miss} pins that
 * nothing reports its defect (a {@code MISS} caught-by line) and gets no row.
 */
public final class UsefulnessRecorder implements BeforeEachCallback, TestWatcher, AfterAllCallback {

    /** The system property naming the file rows are appended to. */
    public static final String OUT = "asyncfindings.out";
    private static final String TAG = "async-finding-";
    /** Marks a test that pins that nothing reports its defect: neither a catch to count nor a twin. */
    private static final String RECORDED_MISS = "recorded-miss";
    private static final ExtensionContext.Namespace NS = ExtensionContext.Namespace.create(UsefulnessRecorder.class);

    @Override
    public void beforeEach(ExtensionContext context) {
        // Before the test's own @BeforeEach, so a failure there does not report the last test's count.
        Usefulness.resetCount();
        context.getStore(NS).put("start", System.nanoTime());
    }

    @Override
    public void testSuccessful(ExtensionContext context) {
        record(context, "PASS", Usefulness.firstThrow());
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        record(context, "FAIL", firstLine(cause));
    }

    @Override
    public void testAborted(ExtensionContext context, Throwable cause) {
        record(context, "SKIP", "aborted: " + firstLine(cause));
    }

    @Override
    public void testDisabled(ExtensionContext context, Optional<String> reason) {
        record(context, "SKIP", "disabled: " + reason.orElse(""));
    }

    @Override
    public void afterAll(ExtensionContext context) {
        Optional<Throwable> failed = context.getExecutionException();
        if (failed.isEmpty() || System.getProperty(OUT) == null) {
            return;
        }
        Set<String> recorded = recorded(context);
        Method[] methods = context.getRequiredTestClass().getDeclaredMethods();
        Arrays.sort(methods, Comparator.comparing(Method::getName));
        for (Method m : methods) {
            if (m.isAnnotationPresent(Test.class) && !recorded.contains(m.getName())
                    && Arrays.stream(m.getAnnotationsByType(Tag.class)).noneMatch(t -> RECORDED_MISS.equals(t.value()))) {
                String finding = Arrays.stream(m.getAnnotationsByType(Tag.class)).map(Tag::value)
                        .filter(t -> t.startsWith(TAG)).map(t -> t.substring(TAG.length())).findFirst().orElse("twin");
                // Neither a catch nor a miss: the test never ran. An assumption is a skip.
                write(context.getRequiredTestClass().getSimpleName(), m.getName(), finding,
                        failed.get() instanceof TestAbortedException ? "SKIP" : "ERROR", 0, 0,
                        "the class failed before this test ran: " + firstLine(failed.get()));
            }
        }
    }

    private static void record(ExtensionContext context, String outcome, String why) {
        if (System.getProperty(OUT) == null || context.getTags().contains(RECORDED_MISS)) {
            return;
        }
        Long start = context.getStore(NS).get("start", Long.class);
        long ms = start == null ? 0 : (System.nanoTime() - start) / 1_000_000;
        long bodies = start == null ? 0 : Usefulness.bodiesToFailure(); // a disabled test ran none
        String finding = context.getTags().stream().filter(t -> t.startsWith(TAG))
                .map(t -> t.substring(TAG.length())).findFirst().orElse("twin");
        String method = context.getRequiredTestMethod().getName();
        context.getParent().ifPresent(parent -> recorded(parent).add(method));
        write(context.getRequiredTestClass().getSimpleName(), method, finding, outcome, ms, bodies, why);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> recorded(ExtensionContext classContext) {
        return classContext.getStore(NS).getOrComputeIfAbsent("recorded", k -> ConcurrentHashMap.newKeySet(), Set.class);
    }

    private static String firstLine(Throwable t) {
        return String.valueOf(t).lines().findFirst().orElse("");
    }

    private static synchronized void write(String cls, String method, String finding, String outcome, long ms,
                                           long bodies, String why) {
        String reason = why.replace('\t', ' ');
        String row = String.join("\t", cls, method, finding, outcome, Long.toString(ms), Long.toString(bodies),
                reason.length() > 200 ? reason.substring(0, 200) : reason);
        Path file = Path.of(System.getProperty(OUT));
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
