package com.example;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.zeromq.SocketType;
import org.zeromq.ZContext;

/**
 * One thread closes a ZContext while workers are still creating sockets from it. Every close() must return; a worker may
 * be refused with an exception. -Dtrials=2000 -Dworkers=4
 */
public final class Teardown {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 2000), workers = Integer.getInteger("workers", 4);
        boolean quiet = Boolean.getBoolean("joinFirst");
        var pool = Executors.newCachedThreadPool(r -> {
            var t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        int done = 0, hung = 0, leakedOpen = 0;
        var refused = new ConcurrentHashMap<String, LongAdder>();
        long begun = System.nanoTime();
        for (int n = 0; n < trials && hung == 0 && System.nanoTime() - begun < TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 120)); n++) {
            var context = new ZContext();
            context.setLinger(0);
            var started = new CountDownLatch(workers);
            var stop = new AtomicBoolean();
            var tasks = new java.util.ArrayList<Future<?>>();
            for (int w = 0; w < workers; w++) {
                tasks.add(pool.submit(() -> {
                    started.countDown();
                    try {
                        for (int i = 0; i < 20 && !stop.get(); i++) context.createSocket(SocketType.PUSH);
                    } catch (Throwable e) {
                        refused.computeIfAbsent(e.getClass().getSimpleName(), k -> new LongAdder()).increment();
                    }
                }));
            }
            started.await();
            if (quiet) for (var t : tasks) t.get();
            var close = pool.submit(context::close);
            try {
                close.get(5, TimeUnit.SECONDS);
                done++;
            } catch (TimeoutException e) {
                hung++;
                System.out.println("RESULT trial " + n + ": close() still blocked after 5 s; sockets the context still lists=" + context.getSockets().size());
                for (var entry : Thread.getAllStackTraces().entrySet()) {
                    for (var frame : entry.getValue()) {
                        if (frame.getClassName().equals("zmq.Ctx") && frame.getMethodName().equals("terminate")) {
                            System.out.println("RESULT blocked in " + java.util.Arrays.stream(entry.getValue()).filter(f -> !f.getClassName().startsWith("jdk") && !f.getClassName().startsWith("java") && !f.getClassName().startsWith("sun")).limit(4).toList());
                        }
                    }
                }
            }
            stop.set(true);
            for (var t : tasks) t.get(5, TimeUnit.SECONDS);
        }
        System.out.println("RESULT workers=" + workers + (quiet ? " joined before close" : " still creating during close") + ": closes returned=" + done + " hung=" + hung + " workers refused=" + refused);
        System.exit(0);
    }
}
