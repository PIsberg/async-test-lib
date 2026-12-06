package com.example;

import com.icegreen.greenmail.util.GreenMail;
import com.icegreen.greenmail.util.ServerSetup;
import jakarta.mail.*;
import jakarta.mail.internet.*;
import java.util.*;

/** Shared helpers: an embedded GreenMail server (SMTP + IMAP) and message builders. */
public final class Util {
    private Util() {}

    public static GreenMail server() {
        var gm = new GreenMail(new ServerSetup[] {new ServerSetup(0, "127.0.0.1", "smtp"), new ServerSetup(0, "127.0.0.1", "imap")});
        gm.start();
        gm.setUser("box@x.test", "box", "pw");
        return gm;
    }

    public static Properties imapProps(int poolSize) {
        var p = new Properties();
        p.put("mail.imap.connectionpoolsize", String.valueOf(poolSize));
        p.put("mail.imap.connectionpooltimeout", "60000");
        p.put("mail.imap.connectiontimeout", "10000");
        p.put("mail.imap.timeout", "20000");
        return p;
    }

    public static MimeMessage msg(Session s, String subject, String body) throws MessagingException {
        var m = new MimeMessage(s);
        m.setFrom(new InternetAddress("a@x.test"));
        m.setRecipient(Message.RecipientType.TO, new InternetAddress("box@x.test"));
        m.setSubject(subject);
        m.setText(body);
        return m;
    }

    public static Store connect(GreenMail gm, Properties props) throws MessagingException {
        var store = Session.getInstance(props).getStore("imap");
        store.connect("127.0.0.1", gm.getImap().getPort(), "box", "pw");
        return store;
    }

    /** Appends n messages with subject "m<i>" and body "body<i>". */
    public static void preload(GreenMail gm, int n) throws MessagingException {
        try (var st = connect(gm, new Properties())) {
            var f = st.getFolder("INBOX"); f.open(Folder.READ_WRITE);
            var s = Session.getInstance(new Properties());
            for (int i = 1; i <= n; i++) f.appendMessages(new Message[] {msg(s, "m" + i, "body" + i)});
            f.close(false);
        }
    }
}
