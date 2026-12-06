package com.example;

import io.rsocket.util.DefaultPayload;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import reactor.core.publisher.Flux;

/**
 * {@code -Dstreams} request streams of {@code -Ditems} numbers each, run together, while the connection is cut every
 * {@code -Devery} ms ({@code -Dcuts} times). With resumption each stream must deliver 0..items-1, each once, in order.
 * -Dkind=stream|channel -Dcleanup=false -Dkeepalive=20000
 */
public final class Streams {
    public static void main(String[] args) throws Exception {
        int streams = Integer.getInteger("streams", 8), items = Integer.getInteger("items", 2000);
        int cuts = Integer.getInteger("cuts", 10), every = Integer.getInteger("every", 300);
        boolean channel = "channel".equals(System.getProperty("kind"));
        try (var echo = new Echo()) {
            var done = new CountDownLatch(streams);
            List<List<Integer>> got = new ArrayList<>();
            var errors = new ConcurrentLinkedQueue<String>();
            for (int s = 0; s < streams; s++) {
                List<Integer> mine = Collections.synchronizedList(new ArrayList<>());
                got.add(mine);
                var source = channel
                        ? echo.client.requestChannel(Echo.numbers(items))
                        : echo.client.requestStream(DefaultPayload.create(Integer.toString(items)));
                int rate = Integer.getInteger("rate", 0);
                (rate > 0 ? source.limitRate(rate) : source).map(Echo::text).subscribe(t -> mine.add(Integer.parseInt(t)),
                        e -> {
                            errors.add(e.toString());
                            done.countDown();
                        }, done::countDown);
            }
            for (int i = 0; i < cuts; i++) {
                Thread.sleep(Boolean.getBoolean("jitter") ? ThreadLocalRandom.current().nextInt(1, every + 1) : every);
                echo.proxy.cut();
            }
            boolean finished = done.await(Integer.getInteger("wait", 60), TimeUnit.SECONDS);
            int exact = 0, missing = 0, extra = 0, disordered = 0;
            for (List<Integer> mine : got) {
                var copy = List.copyOf(mine);
                var distinct = new HashSet<>(copy);
                missing += items - distinct.size();
                extra += copy.size() - distinct.size();
                boolean ordered = true;
                for (int i = 1; i < copy.size(); i++) ordered &= copy.get(i) > copy.get(i - 1);
                if (!ordered) disordered++;
                if (ordered && copy.size() == items) exact++;
            }
            System.out.println("RESULT " + (channel ? "channel" : "stream") + " cuts=" + cuts + " every=" + every + " ms: received=" + got.stream().mapToInt(List::size).sum() + " finished=" + finished
                    + " exact=" + exact + "/" + streams + " missing=" + missing + " repeated=" + extra + " out of order=" + disordered
                    + " errors=" + errors.size() + " client disposed=" + echo.client.isDisposed());
            errors.stream().distinct().limit(3).forEach(e -> System.out.println("RESULT   " + e));
        }
        System.exit(0);
    }
}
