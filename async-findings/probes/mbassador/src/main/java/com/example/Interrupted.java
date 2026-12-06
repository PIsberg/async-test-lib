package com.example;

import java.util.concurrent.atomic.LongAdder;

/**
 * A handler restores the interrupt flag, as code that catches InterruptedException is told to. How many async messages are
 * delivered afterwards? {@code -Dinterrupt=false} is the control.
 */
public final class Interrupted {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Boolean.parseBoolean(System.getProperty("interrupt", "true"))));
        System.exit(0);
    }

    public static String run(boolean interrupt) throws Exception {
        var bus = Buses.create();
        var handled = new LongAdder();
        var listener = new Listener("worker", m -> {
            handled.increment();
            if (interrupt && m.startsWith("slow")) Thread.currentThread().interrupt();
        });
        bus.subscribe(listener);
        for (int i = 0; i < 4; i++) bus.publishAsync("slow" + i);
        Thread.sleep(500);
        long before = handled.sum();
        for (int i = 0; i < 100; i++) bus.publishAsync("job" + i);
        Thread.sleep(2000);
        long after = handled.sum() - before;
        long dispatchers = Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("MsgDispatcher") && t.isAlive()).count();
        boolean pending = bus.hasPendingMessages();
        bus.shutdown();
        return (interrupt ? "handler restores the interrupt flag" : "control") + ": first batch handled=" + before + " of 4, later messages delivered=" + after
                + " of 100, dispatcher threads alive=" + dispatchers + " pending=" + pending;
    }
}
