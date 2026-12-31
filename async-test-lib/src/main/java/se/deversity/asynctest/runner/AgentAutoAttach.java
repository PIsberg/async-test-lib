package se.deversity.asynctest.runner;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.telemetry.TelemetryRegistry;
import se.deversity.vibetags.annotations.AIContract;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Attaches the instrumentation agent from inside the test run: by default whenever the agent
 * artifact is on the test classpath, or as the user asks with {@code -Dasynctest.agent=<agentArgs>}.
 *
 * <p><strong>Why this exists.</strong> Field-level detection needs the agent, and getting the
 * agent attached was the step that lost people. The documented route is
 * {@code -javaagent:/path/to/async-test-agent-<version>.jar}, which means knowing where Maven or
 * Gradle put that jar — a path that differs per machine and per build tool, and that changes on
 * every version bump. The agent has always been able to attach itself at runtime; nothing in the
 * library ever asked it to. From 1.9.2 a property asked. Now adding the artifact is the ask: a user
 * who added it and saw the README's {@code counter++} pass silently had done everything but find
 * one flag.
 *
 * <h4>Which arguments</h4>
 * See {@link #plan}. The default weaves field instructions and collection calls, the two feeds most
 * agent-fed detectors need on unmodified code, but only in the test's own project: the first three
 * segments of the test class's package, so {@code com.acme.shop.order.OrderTest} weaves
 * {@code com.acme.shop}. For {@code AsyncTestRunner.run} it is the package of the body's own class,
 * which the runner passes in place of the library's holder class (#1042). Without an include the
 * agent would weave JUnit and the build tool as well.
 *
 * <h4>Why reflection</h4>
 * {@code ArchitectureTest} forbids the library from depending on the agent module, and rightly:
 * the agent carries Byte Buddy, and a compile-time edge would drag a bytecode-manipulation library
 * into every consumer's test classpath whether or not they instrument anything. The agent's own
 * javadoc names the two supported entry points as {@code -javaagent:} and {@code selfAttach()},
 * so reaching the latter reflectively is the sanctioned route rather than a way around the rule.
 *
 * <h4>Failure policy</h4>
 * Every failure degrades to "no instrumentation" and logs once. A missing agent artifact, a JVM
 * that forbids self-attachment ({@code -Djdk.attach.allowAttachSelf=false}), a security manager —
 * none of them are worth failing somebody's test suite over, because the run is still valid, it
 * just observes less. The absence is already surfaced: {@code ConcurrencyRunner} logs
 * {@code runner.agent.absent} when a detector that needs woven events finds the pipeline dark.
 *
 * @since 1.9.2
 */
@AIContract(reason = "The -Dasynctest.agent values are typed in users' builds and in this repository's own: corpus-eval's recording and agent-off lanes set it to off, and each lane is valid only while the agent stays detached, so renaming or dropping the opt-out silently attaches the agent there and voids both lanes' measurements. This is the fallback, not the recommended route: loading an agent into a running JVM warns on JDK 21+ and JEP 451 says a future JDK will refuse it, so the README quick start attaches at startup with -javaagent and this class must keep logging mode=runtime with a hint naming that route (AttachedByDefaultTest). Its default arguments (fields=true,collections=true, includes= the first three segments of the test class's package, or of the body's class for AsyncTestRunner.run, #1042) are documented in docs/agent/attaching.md section 3.0.1 with measured costs. The default must never attach without an include: an empty includes= weaves JUnit and the build tool in every consumer's test JVM.")
final class AgentAutoAttach {

    private static final Logger log = LoggerFactory.getLogger(AgentAutoAttach.class);

    /**
     * System property carrying the agent argument string. When set, the value is passed through
     * verbatim, so {@code -Dasynctest.agent=includes=com.myapp,fields=true} behaves exactly as the
     * same string after {@code -javaagent:...=} would; {@code off} or {@code false} opts out of the
     * default attach.
     */
    static final String PROPERTY = "asynctest.agent";

    /** Fully-qualified name of the agent entry point, resolved reflectively. */
    private static final String AGENT_CLASS = "se.deversity.asynctest.agent.AsyncTestAgent";

    /** The prefix the agent always ignores, so a test class under it has nothing to weave. */
    private static final String LIBRARY_PACKAGE = "se.deversity.asynctest.";

    /** Package segments of the test class kept as the default {@code includes=}. */
    private static final int INCLUDED_SEGMENTS = 3;

    /** At-most-once per JVM. The agent has its own gate; this one avoids repeating the logging. */
    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean();

    private AgentAutoAttach() {}

    /**
     * What to attach.
     *
     * @param args   the agent argument string, empty for the agent's own defaults
     * @param source {@code property} when the user set {@code asynctest.agent}, {@code classpath}
     *               when the artifact's presence asked for the default
     */
    record Plan(String args, String source) {}

    /**
     * Decides whether to attach and with what, from everything the decision depends on.
     *
     * @param property         the value of {@code asynctest.agent}, or {@code null} when unset
     * @param agentRunning     whether an agent already feeds the telemetry pipeline
     * @param agentOnClasspath whether the agent's entry point resolves
     * @param testPackage      the test class's package, {@code ""} for the default package, or
     *                         {@code null} when the run has no test class
     * @return the attach to make, or {@code null} for none
     */
    static @Nullable Plan plan(@Nullable String property, boolean agentRunning, boolean agentOnClasspath,
                               @Nullable String testPackage) {
        if (agentRunning) {
            return null;
        }
        if (property != null) {
            String switchValue = property.strip();
            if ("off".equalsIgnoreCase(switchValue) || "false".equalsIgnoreCase(switchValue)) {
                return null;
            }
            return new Plan(property, "property");
        }
        // The agent never weaves the library's own package, so no default scopes the weaving there.
        if (!agentOnClasspath || testPackage == null || testPackage.isEmpty() || isLibrary(testPackage)) {
            return null;
        }
        return new Plan("fields=true,collections=true,includes=" + rootOf(testPackage), "classpath");
    }

    /** {@return the first three segments of {@code packageName}, taken for the code its owner wrote} */
    static String rootOf(String packageName) {
        String[] segments = packageName.split("\\.");
        return segments.length <= INCLUDED_SEGMENTS
                ? packageName
                : String.join(".", Arrays.copyOf(segments, INCLUDED_SEGMENTS));
    }

    /** {@return whether the agent never weaves {@code packageName}, being the library's own} */
    static boolean isLibrary(String packageName) {
        return (packageName + ".").startsWith(LIBRARY_PACKAGE);
    }

    /**
     * Attaches the agent if {@link #plan} says to, at most once per JVM.
     *
     * <p>Without the property and without the agent artifact, which is the default for a consumer
     * that did not add it, this costs one failed class lookup per JVM and logs nothing.
     *
     * @param testClass the class of the test being run, or for {@code AsyncTestRunner} the body's
     *                  class, or {@code null} when there is none
     */
    static void attachIfRequested(@Nullable Class<?> testClass) {
        if (!ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        @Nullable Plan plan = plan(System.getProperty(PROPERTY), TelemetryRegistry.isRunning(),
                agentOnClasspath(), testClass == null ? null : testClass.getPackageName());
        if (plan == null) {
            return;
        }
        String agentArgs = plan.args();
        try {
            Class<?> agent = Class.forName(AGENT_CLASS);
            Method selfAttach = agent.getMethod("selfAttach", String.class);
            selfAttach.invoke(null, agentArgs.isEmpty() ? null : agentArgs);
            if ("classpath".equals(plan.source())) {
                // Said once per JVM, at INFO, beside the JVM's own WARNING: the user who reads the
                // warning needs to know which line of their build to change.
                log.info("runner.agent.attached source=classpath mode=runtime args=\"{}\" hint=\"the "
                        + "agent was loaded into the running JVM, which JDK 21+ warns about and JEP 451 "
                        + "says a future JDK will refuse; attach it at startup with -javaagent: (the "
                        + "README quick start has the build snippet)\"", agentArgs);
            } else {
                log.info("runner.agent.attached source={} mode=runtime args=\"{}\"", plan.source(),
                        agentArgs);
            }
        } catch (ClassNotFoundException e) {
            log.warn("runner.agent.attach.failed reason=artifact-missing "
                    + "hint=\"-D{} was set but {} is not on the test classpath; add the "
                    + "async-test-agent artifact as a test dependency, or attach it with "
                    + "-javaagent: instead. Continuing without instrumentation.\"",
                    PROPERTY, AGENT_CLASS);
        } catch (Throwable t) { // NOPMD - broad by design: no attach failure may fail a test run
            log.warn("runner.agent.attach.failed reason=attach-refused source={} "
                    + "hint=\"this JVM refused to load the agent at runtime, which JEP 451 makes the "
                    + "default in a future JDK; attach it at startup with -javaagent: (the README "
                    + "quick start has the build snippet), or set -D{}=off to stop trying. "
                    + "Continuing without instrumentation.\" cause={}",
                    plan.source(), PROPERTY, t.toString());
        }
    }

    private static boolean agentOnClasspath() {
        try {
            Class.forName(AGENT_CLASS, false, AgentAutoAttach.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}
