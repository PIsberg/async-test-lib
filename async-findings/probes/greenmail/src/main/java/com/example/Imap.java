package com.example;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** Writers append M messages each to one IMAP folder while readers list and fetch it; final count must equal appended. */
public final class Imap {
    public static void main(String[] args) throws Exception {
        int writers = Integer.getInteger("writers", 8), readers = Integer.getInteger("readers", 8), per = Integer.getInteger("per", 60);
        var gm = new GreenMail(new ServerSetup(0, "127.0.0.1", "imap"));
        gm.start();
        gm.setUser("box@x.test", "box", "pw");
        var props = new Properties();
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var appended = new LongAdder(); var fetchFail = new LongAdder(); var reads = new LongAdder();
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var pool = Executors.newFixedThreadPool(writers + readers);
        var wdone = new CountDownLatch(writers); var rdone = new CountDownLatch(readers);
        java.util.function.Consumer<Throwable> rec = e -> {
            var msg = String.valueOf(e.getMessage()).split("\n")[0];
            errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (msg.length() > 100 ? msg.substring(0, 100) : msg), k -> new LongAdder()).increment();
        };
        for (int w = 0; w < writers; w++) {
            final int id = w;
            pool.execute(() -> {
                try (var store = Session.getInstance(props).getStore("imap")) {
                    store.connect("127.0.0.1", gm.getImap().getPort(), "box", "pw");
                    var inbox = store.getFolder("INBOX"); inbox.open(Folder.READ_WRITE);
                    for (int i = 0; i < per; i++) {
                        var m = new MimeMessage(Session.getInstance(props));
                        m.setFrom(new InternetAddress("a@x.test")); m.setSubject("w" + id + "-" + i); m.setText("x");
                        inbox.appendMessages(new Message[] {m}); appended.increment();
                    }
                } catch (Throwable e) { rec.accept(e); } finally { wdone.countDown(); }
            });
        }
        for (int r = 0; r < readers; r++) {
            pool.execute(() -> {
                try (var store = Session.getInstance(props).getStore("imap")) {
                    store.connect("127.0.0.1", gm.getImap().getPort(), "box", "pw");
                    while (!stop.get()) {
                        var inbox = store.getFolder("INBOX"); inbox.open(Folder.READ_ONLY);
                        int n = inbox.getMessageCount();
                        for (int i = 1; i <= n; i += 7) { try { inbox.getMessage(i).getSubject(); } catch (MessagingException e) { fetchFail.increment(); } }
                        reads.increment(); inbox.close(false);
                    }
                } catch (Throwable e) { rec.accept(e); } finally { rdone.countDown(); }
            });
        }
        wdone.await(120, TimeUnit.SECONDS); stop.set(true); rdone.await(60, TimeUnit.SECONDS);
        int stored = gm.getReceivedMessages().length;
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + writers + " writers + " + readers + " readers: appended " + appended + ", stored " + stored + ", reader listings " + reads + ", fetch failures " + fetchFail + ", exceptions " + err);
        gm.stop(); System.exit(0);
    }
}
