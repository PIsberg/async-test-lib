package com.example;

import java.util.ArrayList;
import java.util.concurrent.atomic.LongAdder;
import net.engio.mbassy.bus.IMessagePublication;

/** Async publications whose handlers have all run. Does each publication end up finished? -Dmessages=200000 */
public final class Scheduled {
    public static void main(String[] args) throws Exception {
        int messages = Integer.getInteger("messages", 200_000);
        var bus = Buses.create();
        var handled = new LongAdder();
        var listener = new Listener("count", m -> handled.increment());
        bus.subscribe(listener);
        var publications = new ArrayList<IMessagePublication>(messages);
        for (int i = 0; i < messages; i++) publications.add(bus.publishAsync("m"));
        for (int i = 0; i < 3000 && (handled.sum() < messages || bus.hasPendingMessages()); i++) Thread.sleep(10);
        Thread.sleep(1000);
        long unfinished = publications.stream().filter(p -> !p.isFinished()).count();
        long scheduled = publications.stream().filter(IMessagePublication::isScheduled).count();
        System.out.println("RESULT messages=" + messages + " handled=" + handled + ": one second later isFinished() false for " + unfinished + ", isScheduled() true for " + scheduled);
        bus.shutdown();
        System.exit(0);
    }
}
