package com.example;

import jakarta.mail.Session;
import org.eclipse.angus.mail.imap.IdleManager;
import java.util.Properties;
import java.util.concurrent.*;

/**
 * IdleManager.stop() called before the executor has started the select task is lost: the task's first
 * statement is "die = false". The select thread then blocks in Selector.select() forever and
 * isRunning() stays true. No server is needed.
 *
 * <p>Modes: delay (executor starts the task after -Ddelay ms) and busy (single-thread pool whose worker is busy
 * for -Dbusy ms when the manager is created).
 */
public final class IdleStop {
    public static void main(String[] args) throws Exception {
        String mode = System.getProperty("mode", "delay");
        int delay = Integer.getInteger("delay", 300), runs = Integer.getInteger("runs", 20);
        var session = Session.getInstance(new Properties());
        int stuck = 0;
        for (int i = 0; i < runs; i++) {
            ExecutorService pool = null;
            Executor ex;
            if (mode.equals("busy")) {
                pool = Executors.newSingleThreadExecutor(r -> { var t = new Thread(r, "idle-pool"); t.setDaemon(true); return t; });
                pool.execute(() -> { try { Thread.sleep(delay); } catch (InterruptedException e) { } });
                ex = pool;
            } else {
                ex = r -> { var t = new Thread(() -> { try { Thread.sleep(delay); } catch (InterruptedException e) { } r.run(); }, "idle-delayed"); t.setDaemon(true); t.start(); };
            }
            var mgr = new IdleManager(session, ex);
            mgr.stop();                       // caller is done with the manager at once
            Thread.sleep(delay + 400);        // the select task has now started
            boolean running = mgr.isRunning();
            if (running) stuck++;
            if (i == 0) System.out.println("run 0: isRunning() after stop() = " + running);
            if (pool != null) pool.shutdownNow();
        }
        System.out.println("RESULT IdleStop mode=" + mode + " delay=" + delay + " runs=" + runs + " select threads still running after stop(): " + stuck);
        System.exit(stuck == 0 ? 0 : 1);
    }
}
