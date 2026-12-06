package com.example;

import jakarta.mail.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** ONE IMAPStore shared by many threads, each opening its own Folder instance: every message read must carry its own subject and body. */
public final class SharedStore {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), loops = Integer.getInteger("loops", 50), pool = Integer.getInteger("pool", 1), n = Integer.getInteger("n", 20);
        var gm = Util.server();
        Util.preload(gm, n);
        var store = Util.connect(gm, Util.imapProps(pool));
        var wrong = new LongAdder(); var ok = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var ex = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) ex.execute(() -> {
            try {
                for (int l = 0; l < loops; l++) {
                    var f = store.getFolder("INBOX"); f.open(Folder.READ_ONLY);
                    int c = f.getMessageCount();
                    if (c != n) wrong.increment();
                    for (int i = 1; i <= c; i++) {
                        var m = f.getMessage(i);
                        if (("m" + i).equals(m.getSubject()) && ("body" + i).equals(String.valueOf(m.getContent()).trim())) ok.increment(); else wrong.increment();
                    }
                    f.close(false);
                }
            } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
            finally { done.countDown(); }
        });
        boolean finished = done.await(120, TimeUnit.SECONDS);
        System.out.println("RESULT SharedStore threads=" + threads + " pool=" + pool + " finished=" + finished + " ok=" + ok + " wrong=" + wrong + " errors=" + errors);
        ex.shutdownNow(); gm.stop(); System.exit(finished && wrong.sum() == 0 && errors.isEmpty() ? 0 : 1);
    }
}
