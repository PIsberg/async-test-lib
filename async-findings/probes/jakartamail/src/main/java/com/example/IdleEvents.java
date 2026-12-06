package com.example;

import com.icegreen.greenmail.util.GreenMail;
import jakarta.mail.*;
import jakarta.mail.event.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.angus.mail.imap.*;

/** N folders watched by ONE IdleManager; messages appended from another connection; each folder must get one messagesAdded per append. */
public final class IdleEvents {
    public static void main(String[] args) {
        try { run(); } catch (Throwable t) { t.printStackTrace(System.out); System.exit(2); }
    }

    static void run() throws Exception {
        int boxes = Integer.getInteger("boxes", 8), per = Integer.getInteger("per", 20);
        var gm = Util.server();
        var props = new Properties(); props.put("mail.imap.usesocketchannels", "true");
        var session = Session.getInstance(props);
        var ex = Executors.newCachedThreadPool(r -> { var t = new Thread(r); t.setDaemon(true); return t; });
        var mgr = new IdleManager(session, ex);
        var got = new AtomicLong[boxes]; var stores = new Store[boxes]; var folders = new IMAPFolder[boxes];
        for (int b = 0; b < boxes; b++) {
            gm.setUser("b" + b + "@x.test", "b" + b, "pw");
            got[b] = new AtomicLong();
            stores[b] = session.getStore("imap"); stores[b].connect("127.0.0.1", gm.getImap().getPort(), "b" + b, "pw");
            var f = (IMAPFolder) stores[b].getFolder("INBOX"); f.open(Folder.READ_ONLY); folders[b] = f;
            final int id = b;
            f.addMessageCountListener(new MessageCountAdapter() {
                @Override public void messagesAdded(MessageCountEvent e) {
                    got[id].addAndGet(e.getMessages().length);
                    try { mgr.watch(f); } catch (MessagingException x) { System.out.println("rewatch failed " + x); }
                }
            });
            f.getMessageCount(); mgr.watch(f);
        }
        var s = Session.getInstance(new Properties());
        for (int i = 0; i < per; i++) for (int b = 0; b < boxes; b++) {
            var m = Util.msg(s, "s" + i, "x"); m.setRecipient(Message.RecipientType.TO, new jakarta.mail.internet.InternetAddress("b" + b + "@x.test"));
            com.icegreen.greenmail.user.GreenMailUser u = gm.getManagers().getUserManager().getUserByEmail("b" + b + "@x.test");
            u.deliver(new jakarta.mail.internet.MimeMessage(m));
        }
        Thread.sleep(Integer.getInteger("wait", 5000));
        long total = 0; var per0 = new ArrayList<Long>(); for (var g : got) { total += g.get(); per0.add(g.get()); }
        System.out.println("RESULT IdleEvents boxes=" + boxes + " expected=" + (boxes * per) + " received=" + total + " perBox=" + per0 + " managerRunning=" + mgr.isRunning());
        mgr.stop(); Thread.sleep(500); System.out.println("after stop isRunning=" + mgr.isRunning());
        gm.stop(); System.exit(0);
    }
}
