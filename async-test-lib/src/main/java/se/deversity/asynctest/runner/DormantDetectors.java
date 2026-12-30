package se.deversity.asynctest.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.diagnostics.DetectorFeed;
import se.deversity.asynctest.diagnostics.DetectorFeeds;
import se.deversity.asynctest.diagnostics.DetectorTrust;

import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Says when a run named a detector in {@code includes} that nothing could feed (#2335). Its clean report means that it did
 * not look, and a reader takes it for a clean bill of health.
 *
 * <p>Only for a detector the test named. One of a preset or of {@code detectAll} is dormant in most tests, and rightly so.
 */
final class DormantDetectors {

    private static final Logger log = LoggerFactory.getLogger(DormantDetectors.class);

    /** The ones said so far: once per JVM each, as {@code runner.agent.absent} and {@code runner.detector.inert} are. */
    static final Set<DetectorType> ANNOUNCED = ConcurrentHashMap.newKeySet();

    /** The ones those two events speak for when the agent is not attached. */
    private static final Set<DetectorType> SPOKEN_FOR =
            EnumSet.of(DetectorType.ATOMICITY_VIOLATIONS, DetectorType.DAEMON_THREAD_HYGIENE);

    private DormantDetectors() {
    }

    /**
     * Logs one event at INFO for each detector that had nothing to go on.
     *
     * @param neverAskedFor the ones the test named and no code asked for, so nothing was recorded by hand
     * @param testName      the test's method name, for {@code test=}
     * @param agentAttached whether the agent is, which feeds most of them; what it then saw of one is not known here
     */
    static void announce(Set<DetectorType> neverAskedFor, String testName, boolean agentAttached) {
        for (DetectorType type : neverAskedFor) {
            DetectorFeed feed = DetectorFeeds.feedOf(type);
            boolean byAgent = feed == DetectorFeed.AGENT;
            if (feed == DetectorFeed.ZERO_CONFIG || (byAgent && (agentAttached || SPOKEN_FOR.contains(type)))
                    || !ANNOUNCED.add(type)) {
                continue;
            }
            String detector = classNameOf(type);
            log.info("runner.detector.dormant test={} detector={} type={} reason=\"includes names it, and nothing in the run"
                            + " recorded anything for it: {}\" hint=\"{}AsyncTestContext.detector({}.class); until"
                            + " then read a clean report as 'not observed' rather than 'clean'\"",
                    testName, detector, type,
                    byAgent ? "the agent feeds it, and is not attached" : "it hears only what the test records",
                    byAgent ? "start the test JVM with -javaagent:async-test-agent-<version>.jar=fields=true,collections=true,"
                            + " or record through " : "record through ",
                    detector);
        }
    }

    private static String classNameOf(DetectorType type) {
        return DetectorTrust.rows().stream().filter(row -> row.type() == type).findFirst()
                .map(DetectorTrust.Row::detectorClass).orElse(type.name());
    }
}
