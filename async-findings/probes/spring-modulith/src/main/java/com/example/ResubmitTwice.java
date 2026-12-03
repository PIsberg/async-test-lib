package com.example;

import java.util.concurrent.CyclicBarrier;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.modulith.events.FailedEventPublications;
import org.springframework.modulith.events.ResubmissionOptions;

/**
 * Fifty events fail once. Two instances of the application then resubmit the failed publications.
 * Counts how often each was handled. No async-test-lib, no agent.
 *
 * Arguments: "together", "slow-second", "one-after-the-other" (control) or "one-instance" (control),
 * then "h2" (default) or "postgres" (embedded, Windows binaries). "slow-second" is "together" with a
 * second instance that spends 5 ms in its resubmission filter for each publication, which puts it
 * behind the first between reading the list and claiming a row.
 */
public class ResubmitTwice {
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        boolean postgres = args.length > 1 && args[1].equals("postgres");
        String url = postgres ? io.zonky.test.db.postgres.embedded.EmbeddedPostgres.start().getJdbcUrl("postgres", "postgres") : "jdbc:h2:mem:shop;DB_CLOSE_DELAY=-1";
        String user = postgres ? "postgres" : "sa";
        ConfigurableApplicationContext first = Shop.start(url, user), second = Shop.start(url, user);

        int events = 50;
        Shop.behaviour = order -> { throw new IllegalStateException("warehouse down"); };
        for (long order = 0; order < events; order++) Shop.publish(first, order);
        Shop.await(first, "FAILED", events);

        Shop.behaviour = order -> Thread.sleep(50);
        boolean racing = mode.equals("together") || mode.equals("slow-second");
        CyclicBarrier barrier = new CyclicBarrier(2);
        Thread a = new Thread(() -> resubmit(first, racing ? barrier : null, 0));
        Thread b = new Thread(() -> resubmit(second, racing ? barrier : null, mode.equals("slow-second") ? 5 : 0));
        a.start();
        if (!racing) a.join();
        if (!mode.equals("one-instance")) b.start();
        a.join();
        b.join();
        Shop.await(first, "COMPLETED", events);
        Thread.sleep(2000);

        long twice = Shop.shipped.values().stream().filter(n -> n.get() > 1).count();
        System.out.println("RESULT " + (postgres ? "postgres " : "h2 ") + mode + " events=" + events + " handledMoreThanOnce=" + twice
                + " invocationsOverlapping=" + Shop.overlapping.get() + " " + Shop.statuses(first));
        System.exit(0);
    }

    private static void resubmit(ConfigurableApplicationContext app, CyclicBarrier barrier, long millisPerPublication) {
        try {
            if (barrier != null) barrier.await();
            app.getBean(FailedEventPublications.class).resubmit(ResubmissionOptions.defaults().withFilter(publication -> {
                try {
                    Thread.sleep(millisPerPublication);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }));
        } catch (Exception e) {
            System.out.println("resubmit failed: " + e);
        }
    }
}
