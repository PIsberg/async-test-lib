package com.example;

import com.alibaba.csp.sentinel.*;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.alibaba.csp.sentinel.slots.block.RuleConstant;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRule;
import com.alibaba.csp.sentinel.slots.block.degrade.DegradeRuleManager;
import com.alibaba.csp.sentinel.slots.block.degrade.circuitbreaker.*;
import java.util.List;

/** Exception-count circuit breakers set up through the public API. */
public final class Breakers {
    /** Opens after more than {@code errors} failures, and then stays open for {@code windowSeconds}. */
    public static void rule(String resource, int errors, int windowSeconds) {
        var rule = new DegradeRule(resource).setGrade(RuleConstant.DEGRADE_GRADE_EXCEPTION_COUNT).setCount(errors)
                .setTimeWindow(windowSeconds).setMinRequestAmount(1).setStatIntervalMs(60_000);
        DegradeRuleManager.loadRules(List.of(rule));
    }

    private static final java.util.Map<String, CircuitBreaker.State> STATES = new java.util.concurrent.ConcurrentHashMap<>();

    static {
        EventObserverRegistry.getInstance().addStateChangeObserver("track", (from, to, rule, value) -> STATES.put(rule.getResource(), to));
    }

    /** The last state change the breaker announced; closed until it announces one. */
    public static CircuitBreaker.State state(String resource) {
        return STATES.getOrDefault(resource, CircuitBreaker.State.CLOSED);
    }

    public static AsyncEntry enter(String resource) {
        try {
            return SphU.asyncEntry(resource);
        } catch (BlockException blocked) {
            return null;
        }
    }

    public static void succeed(AsyncEntry entry) {
        entry.exit();
    }

    public static void fail(AsyncEntry entry) {
        Tracer.traceEntry(new IllegalStateException("dependency down"), entry);
        entry.exit();
    }
}
