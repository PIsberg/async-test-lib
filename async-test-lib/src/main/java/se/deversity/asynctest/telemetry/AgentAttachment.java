package se.deversity.asynctest.telemetry;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;

/**
 * What the agent said about itself when it attached: its arguments, the options it was not given, and what its
 * {@code includes=} matched. {@link TelemetryRegistry} has the public entry points, which the agent calls.
 */
final class AgentAttachment {

    private AgentAttachment() { }

    /**
     * The analysing agent options the attached agent runs without, {@code null} until an agent
     * installed (#2045).
     */
    private static volatile @Nullable Set<String> agentOptionsOff;

    /** Behind {@link TelemetryRegistry#agentInstalled}. */
    static void agentInstalled(boolean fields, boolean collections) {
        List<String> off = new ArrayList<>();
        if (!fields) {
            off.add("fields");
        }
        if (!collections) {
            off.add("collections");
        }
        agentOptionsOff = Set.copyOf(off);
    }

    /** Behind {@link TelemetryRegistry#agentOptionsNotSet}. */
    static Set<String> agentOptionsNotSet() {
        Set<String> off = agentOptionsOff;
        return off == null ? Set.of() : off;
    }

    /** The arguments the agent was attached with, or {@code null} when none said so (#2047). */
    private static volatile @Nullable String agentArguments;

    /** Behind {@link TelemetryRegistry#agentAttachedWith}. */
    static void agentAttachedWith(@Nullable String arguments) {
        agentArguments = arguments == null ? "" : arguments;
    }

    /** Behind {@link TelemetryRegistry#agentArguments}. */
    static @Nullable String agentArguments() {
        return agentArguments;
    }

    /** The agent's {@code includes=} prefixes, empty when it was given none (#2044). */
    private static volatile List<String> includePrefixes = List.of();

    /** How many classes the agent has woven so far under a prefix of {@link #includePrefixes}. */
    private static volatile @Nullable ToIntFunction<String> wovenUnder;

    /** The prefixes {@link #claimUnmatchedIncludes()} has already handed out. */
    private static final Set<String> UNMATCHED_CLAIMED = ConcurrentHashMap.newKeySet();

    /** Behind {@link TelemetryRegistry#includesWoven}. */
    static void includesWoven(List<String> prefixes, ToIntFunction<String> wovenUnder) {
        AgentAttachment.wovenUnder = wovenUnder;
        includePrefixes = List.copyOf(prefixes);
    }

    /** Behind {@link TelemetryRegistry#claimUnmatchedIncludes}. */
    static List<String> claimUnmatchedIncludes() {
        ToIntFunction<String> counts = wovenUnder;
        if (counts == null) {
            return List.of();
        }
        List<String> unmatched = new ArrayList<>();
        for (String prefix : includePrefixes) {
            if (counts.applyAsInt(prefix) == 0 && UNMATCHED_CLAIMED.add(prefix)) {
                unmatched.add(prefix);
            }
        }
        return unmatched;
    }

    /** Forgets what {@link #includesWoven} registered and what was claimed; tests only. */
    static void resetIncludesForTesting() {
        includePrefixes = List.of();
        wovenUnder = null;
        UNMATCHED_CLAIMED.clear();
    }
}
