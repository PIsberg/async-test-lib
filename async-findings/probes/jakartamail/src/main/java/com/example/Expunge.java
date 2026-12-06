package com.example;

import jakarta.mail.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * ONE shared open IMAP Folder: readers fetch subject then body of message i; a second connection deletes
 * and expunges messages and appends new ones. A reader may see MessageRemovedException, never a subject
 * from one message and a body from another.
 */
public final class Expunge {
    public static void main(String[] args) throws Exception {
        int readers = Integer.getInteger("readers", 8), n = Integer.getInteger("n", 60), secs = Integer.getInteger("secs", 10);
        var gm = Util.server();
        Util.preload(gm, n);
        var store = Util.connect(gm, Util.imapProps(Integer.getInteger("pool", 1)));
        var shared = store.getFolder("INBOX"); shared.open(Folder.READ_WRITE);
        var stop = new AtomicBoolean(); var mismatch = new LongAdder(); var good = new LongAdder(); var removed = new LongAdder();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var ex = Executors.newFixedThreadPool(readers + 2); var done = new CountDownLatch(readers + 2);
        java.util.function.Consumer<Throwable> rec = e -> errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
        for (int r = 0; r < readers; r++) ex.execute(() -> {
            var rnd = new Random();
            try {
                while (!stop.get()) {
                    int c = shared.getMessageCount(); if (c == 0) continue;
                    try {
                        var m = shared.getMessage(1 + rnd.nextInt(c));
                        String s = m.getSubject(); String b = String.valueOf(m.getContent()).trim();
                        if (s != null && b.equals("body" + s.substring(1))) good.increment(); else mismatch.increment();
                    } catch (MessageRemovedException | IndexOutOfBoundsException e) { removed.increment(); }
                }
            } catch (Throwable e) { rec.accept(e); } finally { done.countDown(); }
        });
        ex.execute(() -> { // deleter on its own connection
            try (var st = Util.connect(gm, new Properties())) {
                var f = st.getFolder("INBOX"); f.open(Folder.READ_WRITE);
                var rnd = new Random();
                while (!stop.get()) {
                    int c = f.getMessageCount(); if (c > 3) { f.getMessage(1 + rnd.nextInt(c)).setFlag(Flags.Flag.DELETED, true); f.expunge(); }
                }
            } catch (Throwable e) { rec.accept(e); } finally { done.countDown(); }
        });
        ex.execute(() -> { // appender, keeps numbering "m<k>"/"body<k>" with k unique
            try (var st = Util.connect(gm, new Properties())) {
                var f = st.getFolder("INBOX"); f.open(Folder.READ_WRITE);
                var s = Session.getInstance(new Properties()); int k = 1000;
                while (!stop.get()) { f.appendMessages(new Message[] {Util.msg(s, "m" + k, "body" + k)}); k++; Thread.sleep(5); }
            } catch (Throwable e) { rec.accept(e); } finally { done.countDown(); }
        });
        Thread.sleep(secs * 1000L); stop.set(true);
        boolean fin = done.await(60, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT Expunge readers=" + readers + " finished=" + fin + " good=" + good + " removed=" + removed + " MISMATCH=" + mismatch + " errors=" + err);
        ex.shutdownNow(); gm.stop(); System.exit(0);
    }
}
