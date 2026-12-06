package com.example;

import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** One parsed multipart MimeMessage read by many threads (getContent, writeTo, headers). Documented not thread-safe for writes; reads are the question. */
public final class MimeShare {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), loops = Integer.getInteger("loops", 2000);
        var s = Session.getInstance(new Properties());
        var mp = new MimeMultipart();
        for (int i = 0; i < 4; i++) { var bp = new MimeBodyPart(); bp.setText("part" + i + "-" + "x".repeat(200)); mp.addBodyPart(bp); }
        var src = new MimeMessage(s); src.setFrom(new InternetAddress("a@x.test")); src.setSubject("shared"); src.setContent(mp); src.saveChanges();
        var bos = new ByteArrayOutputStream(); src.writeTo(bos);
        byte[] raw = bos.toByteArray();
        var wrong = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        for (int round = 0; round < Integer.getInteger("rounds", 200); round++) {
            var shared = new MimeMessage(s, new ByteArrayInputStream(raw)); // fresh, unparsed each round: lazy parse races
            var start = new CountDownLatch(1); var done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final int id = t;
                new Thread(() -> {
                    try {
                        start.await();
                        switch (id % 3) {
                            case 0 -> { var c = (Multipart) shared.getContent(); if (c.getCount() != 4) wrong.increment();
                                for (int i = 0; i < c.getCount(); i++) if (!String.valueOf(c.getBodyPart(i).getContent()).startsWith("part" + i + "-")) wrong.increment(); }
                            case 1 -> { var o = new ByteArrayOutputStream(); shared.writeTo(o); if (!new String(o.toByteArray()).contains("part3-")) wrong.increment(); }
                            default -> { if (!"shared".equals(shared.getSubject()) || shared.getSize() <= 0 || !shared.isMimeType("multipart/*")) wrong.increment();
                                try (var in = shared.getInputStream()) { if (in.readAllBytes().length < 800) wrong.increment(); } }
                        }
                    } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                    finally { done.countDown(); }
                }).start();
            }
            start.countDown(); done.await();
        }
        System.out.println("RESULT MimeShare threads=" + threads + " wrong=" + wrong + " errors=" + errors);
        System.exit(wrong.sum() == 0 && errors.isEmpty() ? 0 : 1);
    }
}
