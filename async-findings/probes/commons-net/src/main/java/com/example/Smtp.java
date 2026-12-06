package com.example;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.icegreen.greenmail.util.*;
import org.apache.commons.net.io.CopyStreamAdapter;
import org.apache.commons.net.io.CopyStreamEvent;
import org.apache.commons.net.smtp.*;

/** N SMTPClient instances send uniquely tagged messages to an embedded GreenMail; every message must arrive once with its own body. */
public final class Smtp {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 50);
        var gm = new GreenMail(ServerSetupTest.SMTP); gm.start();
        int port = gm.getSmtp().getPort();
        var failed = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>(); var cmds = new LongAdder();
        var pool = Executors.newFixedThreadPool(threads); var latch = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) { int id = t; pool.execute(() -> {
            var c = new SMTPClient();
            try {
                c.addProtocolCommandListener(new org.apache.commons.net.PrintCommandListener(new PrintWriter(Writer.nullWriter())));
                c.addProtocolCommandListener(new org.apache.commons.net.ProtocolCommandListener() {
                    public void protocolCommandSent(org.apache.commons.net.ProtocolCommandEvent e) { cmds.increment(); }
                    public void protocolReplyReceived(org.apache.commons.net.ProtocolCommandEvent e) { }
                });
                c.setDefaultTimeout(30000); c.connect("127.0.0.1", port);
                if (!SMTPReply.isPositiveCompletion(c.getReplyCode())) throw new IOException("greeting");
                c.helo("probe");
                for (int i = 0; i < per; i++) {
                    var h = new SimpleSMTPHeader("a@example.org", "b" + id + "@example.org", "m-" + id + "-" + i);
                    c.setSender("a@example.org"); c.addRecipient("b" + id + "@example.org");
                    var w = c.sendMessageData();
                    if (w == null) { failed.increment(); continue; }
                    w.write(h.toString()); w.write("body-" + id + "-" + i + "\r\n"); w.close();
                    if (!c.completePendingCommand()) failed.increment();
                }
                c.quit();
            } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
            finally { try { c.disconnect(); } catch (Exception ignore) { } latch.countDown(); }
        }); }
        latch.await(300, TimeUnit.SECONDS);
        gm.waitForIncomingEmail(5000, threads * per);
        var msgs = gm.getReceivedMessages(); int wrong = 0; var seen = new HashSet<String>(); int dup = 0;
        for (var m : msgs) { String subj = m.getSubject(); String body = GreenMailUtil.getBody(m).trim();
            if (!seen.add(subj)) dup++;
            if (!body.equals("body-" + subj.substring(2))) wrong++; }
        System.out.println("RESULT smtp " + threads + "x" + per + ": expected " + threads * per + " received " + msgs.length + " duplicates " + dup + " wrong body " + wrong + " failed sends " + failed + " listener calls " + cmds + " errors " + errors);
        gm.stop(); System.exit(0);
    }
}
