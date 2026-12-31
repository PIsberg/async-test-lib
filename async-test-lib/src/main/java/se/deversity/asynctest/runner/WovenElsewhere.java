package se.deversity.asynctest.runner;

import se.deversity.asynctest.telemetry.WovenCode;

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Names {@code includes=} when an agent told {@code fields=true} and no package wove mostly other people's classes (#2352).
 *
 * <p>An agent the runner attaches by itself stays in the test's package (#1042). One configured by hand weaves all it may, and
 * the libraries around the test then cost most of the time, which can also keep a race from happening.
 */
final class WovenElsewhere {

    /** Fewer classes than this outside the test's own packages are not worth a line: a small library or two. */
    static final int WORTH_SAYING = 200;

    private static final AtomicBoolean ANNOUNCED = new AtomicBoolean();

    private WovenElsewhere() { }

    /**
     * Prints the line to {@code System.err}, where the reports go, once per JVM.
     *
     * @param testClass the class of the test whose run ended
     */
    static void announce(Class<?> testClass) {
        if (ANNOUNCED.get()) {
            return;
        }
        String line = line(WovenCode.names(), testClass.getPackageName());
        if (!line.isEmpty() && ANNOUNCED.compareAndSet(false, true)) {
            System.err.println(line);
        }
    }

    /**
     * {@return the line, or the empty string when few of {@code woven} are outside the packages of the test, or when those
     * cannot be told}
     *
     * @param woven       the names of the classes the agent wove without an {@code includes=}
     * @param testPackage the package of the test
     */
    static String line(Collection<String> woven, String testPackage) {
        if (woven.size() < WORTH_SAYING || testPackage.isEmpty() || AgentAutoAttach.isLibrary(testPackage)) {
            return "";
        }
        String own = AgentAutoAttach.rootOf(testPackage);
        Map<String, Integer> elsewhere = new TreeMap<>();
        int classes = 0;
        for (String name : woven) {
            if (!name.startsWith(own + ".")) {
                elsewhere.merge(AgentAutoAttach.rootOf(name.substring(0, Math.max(0, name.lastIndexOf('.')))), 1, Integer::sum);
                classes++;
            }
        }
        if (classes < WORTH_SAYING) {
            return "";
        }
        Map.Entry<String, Integer> most = elsewhere.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
        return "[AsyncTest] The agent has fields=true and no includes=, and has woven " + classes + " classes outside " + own
                + ", " + most.getValue() + " of them in " + most.getKey() + ". That slows the run, which can keep a race from"
                + " happening. includes=" + own + " leaves them alone, and then no race inside them is reported."
                + " Printed once per JVM.";
    }
}
