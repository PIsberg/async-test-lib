package se.deversity.asynctest;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;

import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

/**
 * Fails a test class that leaves JVM-wide state changed, unless it has a JVM to itself.
 *
 * <p>Test classes share a JVM (#2336), so a system property or a default exception handler that one
 * class leaves behind changes what the next one tests. The class that then fails is not the one at
 * fault, and which class it is depends on the order. This compares the state before and after each
 * class and fails the one that changed it.
 *
 * <p>JUnit registers it for every class through {@code META-INF/services} and
 * {@code junit-platform.properties} in the test resources; {@code SharedJvmGuardTest} pins that
 * registration. Classes tagged {@link IsolatedJvm} are not compared, and neither are nested classes:
 * those are the subjects an {@code EngineTestKit} test runs, or {@code @Nested} parts of a class
 * that is compared as a whole.
 *
 * <p>Under pitest it compares nothing. There the tagged classes share the JVM too, and one failure
 * in the coverage pass costs the whole run its score.
 *
 * <p>It sees what it can read cheaply. A static map in the library, a thread left running or a
 * pinned carrier it does not see.
 */
public final class SharedJvmGuard implements BeforeAllCallback, AfterAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace.create(SharedJvmGuard.class);

    @Override
    public void beforeAll(ExtensionContext context) {
        if (!Boolean.getBoolean(AllocationBudgets.MUTATION_RUN_PROPERTY) && sharesItsJvm(context.getRequiredTestClass())) {
            context.getStore(NAMESPACE).put(context.getRequiredTestClass(), State.now());
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        State before = context.getStore(NAMESPACE).remove(context.getRequiredTestClass(), State.class);
        if (before == null) {
            return;
        }
        List<String> changes = before.changesTo(State.now());
        if (!changes.isEmpty()) {
            fail(context.getRequiredTestClass().getName() + " leaves the JVM it shares with other test classes changed: "
                    + String.join("; ", changes)
                    + ". Put it back in @AfterEach, @AfterAll or a finally, or tag the class @IsolatedJvm if it cannot be.");
        }
    }

    static boolean sharesItsJvm(Class<?> testClass) {
        return !testClass.isMemberClass() && !AnnotationSupport.isAnnotated(testClass, IsolatedJvm.class);
    }

    /** Set by the JDK the first time a recording starts in the JVM, and never cleared. */
    private static final Set<String> SET_BY_THE_JDK = Set.of("jdk.jfr.repository");

    /** The JVM-wide state a test class can change and put back. */
    record State(Map<String, String> properties, Thread.UncaughtExceptionHandler handler, PrintStream out,
            PrintStream err, InputStream in, Locale locale, TimeZone zone, ClassLoader loader, boolean interrupted,
            Map<String, String> loggers, int listeners, boolean telemetry, boolean locksHeld,
            AsyncTestContext context) {

        static State now() {
            // Asked for first: the first question in a JVM sets user.timezone, which is no test's doing.
            TimeZone zone = TimeZone.getDefault();
            Map<String, String> properties = new HashMap<>();
            for (String name : System.getProperties().stringPropertyNames()) {
                if (!SET_BY_THE_JDK.contains(name)) {
                    properties.put(name, System.getProperty(name));
                }
            }
            return new State(properties, Thread.getDefaultUncaughtExceptionHandler(), System.out, System.err, System.in,
                    Locale.getDefault(), zone, Thread.currentThread().getContextClassLoader(),
                    Thread.currentThread().isInterrupted(), configuredLoggers(), AsyncTestListenerRegistry.getListenerCount(),
                    TelemetryRegistry.isRunning(), HeldLocks.anyHeld(), AsyncTestContext.currentContext());
        }

        /** Each logger given a level or an appender, by name: one that only exists says nothing. */
        private static Map<String, String> configuredLoggers() {
            Map<String, String> configured = new TreeMap<>();
            if (LoggerFactory.getILoggerFactory() instanceof LoggerContext logback) {
                for (Logger logger : logback.getLoggerList()) {
                    int appenders = 0;
                    for (var it = logger.iteratorForAppenders(); it.hasNext(); ) {
                        Appender<ILoggingEvent> ignored = it.next();
                        appenders++;
                    }
                    if (logger.getLevel() != null || appenders > 0) {
                        configured.put(logger.getName(), logger.getLevel() + " with " + appenders + " appenders");
                    }
                }
            }
            return configured;
        }

        List<String> changesTo(State after) {
            List<String> changes = new ArrayList<>();
            compareMaps("system property ", properties, after.properties, changes);
            compareMaps("logger ", loggers, after.loggers, changes);
            compare("default uncaught exception handler", handler, after.handler, changes);
            compare("System.out", out, after.out, changes);
            compare("System.err", err, after.err, changes);
            compare("System.in", in, after.in, changes);
            compare("default locale", locale, after.locale, changes);
            compare("default time zone", zone, after.zone, changes);
            compare("context class loader", loader, after.loader, changes);
            compare("interrupt flag of the test thread", interrupted, after.interrupted, changes);
            compare("listeners in AsyncTestListenerRegistry", listeners, after.listeners, changes);
            compare("TelemetryRegistry running", telemetry, after.telemetry, changes);
            compare("locks the test thread holds in HeldLocks", locksHeld, after.locksHeld, changes);
            compare("AsyncTestContext installed on the test thread", context, after.context, changes);
            return changes;
        }

        private static void compareMaps(String what, Map<String, String> before, Map<String, String> after,
                List<String> changes) {
            TreeSet<String> names = new TreeSet<>(before.keySet());
            names.addAll(after.keySet());
            for (String name : names) {
                compare(what + name, before.get(name), after.get(name), changes);
            }
        }

        private static void compare(String what, Object before, Object after, List<String> changes) {
            if (!Objects.equals(before, after)) {
                changes.add(what + " was " + before + " and is " + after);
            }
        }
    }
}
