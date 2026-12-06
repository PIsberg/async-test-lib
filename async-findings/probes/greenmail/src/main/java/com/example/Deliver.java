package com.example;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** N threads each send M mails over SMTP to the same recipient (and to per-thread recipients); count what arrives, by id. */
public final class Deliver {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 50);
        var gm = new GreenMail(new ServerSetup[] {new ServerSetup(0, "127.0.0.1", "smtp"), new ServerSetup(0, "127.0.0.1", "imap")});
        gm.start();
        int smtpPort = gm.getSmtp().getPort();
        gm.setUser("shared@x.test", "shared", "pw");
        for (int t = 0; t < threads; t++) gm.setUser("u" + t + "@x.test", "u" + t, "pw");
        var errors = new ConcurrentHashMap<String, LongAdder>();
        var sent = new LongAdder();
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        var props = new Properties();
        props.put("mail.smtp.host", "127.0.0.1"); props.put("mail.smtp.port", String.valueOf(smtpPort));
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    var session = Session.getInstance(props);
                    for (int i = 0; i < per; i++) {
                        var m = new MimeMessage(session);
                        m.setFrom(new InternetAddress("from@x.test"));
                        m.setRecipient(Message.RecipientType.TO, new InternetAddress(i % 2 == 0 ? "shared@x.test" : "u" + id + "@x.test"));
                        m.setSubject("m-" + id + "-" + i);
                        m.setText("body " + id + " " + i);
                        Transport.send(m);
                        sent.increment();
                    }
                } catch (Throwable e) {
                    var msg = String.valueOf(e.getMessage()).split("\n")[0];
                    errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + (msg.length() > 100 ? msg.substring(0, 100) : msg), k -> new LongAdder()).increment();
                } finally { done.countDown(); }
            });
        }
        done.await(120, TimeUnit.SECONDS);
        gm.waitForIncomingEmail(5000, (int) sent.sum());
        var seen = new HashMap<String, Integer>();
        for (var m : gm.getReceivedMessages()) seen.merge(m.getSubject(), 1, Integer::sum);
        int dup = 0, missing = 0;
        for (int t = 0; t < threads; t++) for (int i = 0; i < per; i++) {
            int c = seen.getOrDefault("m-" + t + "-" + i, 0);
            if (c == 0) missing++; else if (c > 1) dup++;
        }
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + per + " mails: sent " + sent + ", stored " + gm.getReceivedMessages().length + ", missing " + missing + ", duplicated " + dup + ", exceptions " + err);
        gm.stop();
        System.exit(0);
    }
}
