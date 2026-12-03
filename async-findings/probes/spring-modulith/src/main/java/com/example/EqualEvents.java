package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Two publications are in flight in one application. The listener succeeds slowly for the first and
 * fails quickly for the second. Prints what the registry recorded. No async-test-lib, no agent.
 *
 * Arguments: "equal" (both are OrderPaid(7)) or "distinct" (control: OrderPaid(7) and OrderPaid(8)),
 * then "failure-first" (default: the failing invocation ends first) or "success-first".
 */
public class EqualEvents {
    public static void main(String[] args) throws Exception {
        ConfigurableApplicationContext app = Shop.start("jdbc:h2:mem:shop;DB_CLOSE_DELAY=-1", "sa");
        String order_ = args.length > 1 ? args[1] : "failure-first";
        boolean failureFirst = order_.equals("failure-first");
        AtomicInteger calls = new AtomicInteger(), failures = new AtomicInteger(), successes = new AtomicInteger();
        Shop.behaviour = order -> {
            if (calls.incrementAndGet() == 1) {
                Thread.sleep(failureFirst ? 1500 : 800);
                successes.incrementAndGet();
            } else {
                Thread.sleep(failureFirst ? 200 : 1500);
                failures.incrementAndGet();
                throw new IllegalStateException("warehouse down");
            }
        };
        Shop.publish(app, 7);
        while (calls.get() < 1) Thread.sleep(10);
        Shop.publish(app, args[0].equals("equal") ? 7 : 8);
        Thread.sleep(4000);
        System.out.println("RESULT " + args[0] + " " + order_ + " succeeded=" + successes.get() + " failed=" + failures.get() + " registry=" + Shop.statuses(app));
        Shop.behaviour = order -> successes.incrementAndGet();
        Shop.resubmitFailed(app);
        Thread.sleep(2000);
        System.out.println("RESULT " + args[0] + " " + order_ + " afterResubmit succeeded=" + successes.get() + " registry=" + Shop.statuses(app));
        System.exit(0);
    }
}
