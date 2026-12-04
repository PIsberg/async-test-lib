package com.example;

import java.util.concurrent.*;

/** One caller pays and one cancels the same new order; only one of the two can apply. What is each told? */
public final class PayOrCancel {
    public static void main(String[] args) throws Exception {
        boolean together = args[0].equals("together");
        int rounds = Integer.parseInt(args[1]);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int bothAccepted = 0, bothAcceptedPaid = 0, bothAcceptedCancelled = 0, bothRan = 0, oneAccepted = 0, errors = 0, toldNotAccepted = 0, errorEvents = 0;
        for (int i = 0; i < rounds; i++) {
            Orders.Order o = Orders.create();
            boolean pay, cancel;
            if (together) {
                CyclicBarrier gate = new CyclicBarrier(2);
                var a = pool.submit(() -> { gate.await(); return o.send(Orders.E.PAY); });
                var b = pool.submit(() -> { gate.await(); return o.send(Orders.E.CANCEL); });
                pay = a.get(10, TimeUnit.SECONDS);
                cancel = b.get(10, TimeUnit.SECONDS);
            } else {
                pay = i % 2 == 0 ? o.send(Orders.E.PAY) : false;
                cancel = o.send(Orders.E.CANCEL);
                if (i % 2 == 1) pay = o.send(Orders.E.PAY);
            }
            if (o.machine.hasStateMachineError()) errors++;
            if (pay && cancel) {
                bothAccepted++;
                if (o.notAccepted.get() > 0) toldNotAccepted++;
                if (o.errors.get() > 0) errorEvents++;
                if (o.machine.getState().getId() == Orders.S.PAID) bothAcceptedPaid++;
                if (o.machine.getState().getId() == Orders.S.CANCELLED) bothAcceptedCancelled++;
            } else if (pay || cancel) {
                oneAccepted++;
            }
            if (o.charged.get() + o.cancelled.get() > 1) bothRan++;
        }
        System.out.println("RESULT " + args[0] + " rounds=" + rounds + " oneAccepted=" + oneAccepted + " bothAccepted=" + bothAccepted
                + " (endedPaid=" + bothAcceptedPaid + " endedCancelled=" + bothAcceptedCancelled + ") bothActionsRan=" + bothRan + " bothAcceptedYetListenerSaidNotAccepted=" + toldNotAccepted
                + " bothAcceptedYetListenerSawError=" + errorEvents + " machineError=" + errors);
        System.exit(0);
    }
}
