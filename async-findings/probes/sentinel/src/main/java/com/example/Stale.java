package com.example;

/**
 * A call that started while the breaker was closed finishes while the breaker is half open and its probe is still in
 * flight. The probe's result should decide. One thread, public API only. {@code -Dslow=false} is the control.
 */
public final class Stale {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Boolean.parseBoolean(System.getProperty("slow", "true"))));
        System.exit(0);
    }

    public static String run(boolean slowCall) throws Exception {
        String resource = "payments-" + slowCall + "-" + System.nanoTime();
        Breakers.rule(resource, 2, 1);
        var slow = slowCall ? Breakers.enter(resource) : null;
        for (int i = 0; i < 3; i++) Breakers.fail(Breakers.enter(resource));
        var afterFailures = Breakers.state(resource);
        Thread.sleep(1200);
        var probe = Breakers.enter(resource);
        var whileProbing = Breakers.state(resource);
        if (slow != null) Breakers.succeed(slow);
        var afterSlow = Breakers.state(resource);
        var other = Breakers.enter(resource);
        boolean admitted = other != null;
        if (admitted) Breakers.succeed(other);
        Breakers.fail(probe);
        var afterProbe = Breakers.state(resource);
        return (slowCall ? "with a slow earlier call" : "control") + ": after failures=" + afterFailures + " probing=" + whileProbing
                + " after the earlier call returned=" + afterSlow + " another call admitted before the probe ended=" + admitted
                + " after the probe failed=" + afterProbe;
    }
}
