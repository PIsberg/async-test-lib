package com.example;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers send one mail each, per round, to one GreenMail recipient. No assertion; stored count compared with sent. */
class SmtpSharedTest {
    static GreenMail gm;
    static final AtomicLong sent = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() {
        gm = new GreenMail(new ServerSetup(0, "127.0.0.1", "smtp"));
        gm.start();
        gm.setUser("shared@x.test", "shared", "pw");
    }

    @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void send() {
        try {
            var props = new Properties();
            props.put("mail.smtp.host", "127.0.0.1");
            props.put("mail.smtp.port", String.valueOf(gm.getSmtp().getPort()));
            var m = new MimeMessage(Session.getInstance(props));
            m.setFrom(new InternetAddress("from@x.test"));
            m.setRecipient(Message.RecipientType.TO, new InternetAddress("shared@x.test"));
            m.setSubject("s");
            m.setText("b");
            Transport.send(m);
            sent.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() throws Exception {
        gm.waitForIncomingEmail(5000, (int) sent.get());
        System.out.println("RESULT sent=" + sent + " stored=" + gm.getReceivedMessages().length + " send failures=" + failed);
        gm.stop();
    }
}
