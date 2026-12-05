package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * ResetOnDisconnect=Y on both sides (set -Dreset=true). Sender threads keep sending while the connection is dropped. Orders
 * sent around a reset may be discarded; orders sent after the senders stopped and the session logged on again must arrive.
 * -Dstore= -Dsenders=4 -Drounds=15 -Dpause=500 -Dsenders-stop=false
 */
public final class Reset {
    /** Every message the client stored under 1..next-1 must be readable and carry that sequence number. */
    static String check(Fix fix) throws Exception {
        var session = fix.session(fix.clientId);
        int next = session.getExpectedSenderNum();
        var all = new ArrayList<String>();
        try {
            session.getStore().get(1, next - 1, all);
        } catch (Exception e) {
            return "cannot be read: " + e;
        }
        var seen = new HashSet<Integer>();
        char soh = 1;
        for (String m : all) {
            int at = m.indexOf(soh + "34=");
            if (!m.startsWith("8=FIX") || at < 0) return "holds damaged text: " + m.substring(0, Math.min(60, m.length())).replace(soh, (char) 124);
            seen.add(Integer.parseInt(m.substring(at + 4, m.indexOf(soh, at + 4))));
        }
        if (seen.size() == next - 1) return null;
        for (int k = 1; k < next; k++) {
            var one = new ArrayList<String>();
            session.getStore().get(k, k, one);
            for (String m : one) {
                if (!m.contains(soh + "34=" + k + soh)) {
                    String id = fix.client.numbered.get(k);
                    System.out.println("RESULT   stored under " + k + ": " + m.replace(soh, (char) 124));
                    System.out.println("RESULT   the order numbered " + k + " was " + id + ", the server has it: " + fix.server.received.containsKey(id));
                }
            }
            if (one.isEmpty()) {
                String id = fix.client.numbered.get(k);
                System.out.println("RESULT   nothing stored under " + k + ", the order numbered " + k + " was " + id + ", the server has it: " + fix.server.received.containsKey(id));
            }
        }
        return "has " + seen.size() + " of " + (next - 1) + " sequence numbers, " + all.size() + " entries";
    }

    /** Orders that are in the client store under a number of the current sequence and that the server never got. */
    static int undelivered(Fix fix) {
        var session = fix.session(fix.clientId);
        var all = new ArrayList<String>();
        try {
            session.getStore().get(1, session.getExpectedSenderNum() - 1, all);
        } catch (Exception e) {
            return 0; // check() reports it
        }
        char soh = 1;
        int n = 0;
        for (String m : all) {
            int at = m.indexOf(soh + "11=");
            if (at >= 0 && !fix.server.received.containsKey(m.substring(at + 4, m.indexOf(soh, at + 4)))) n++;
        }
        return n;
    }

    public static void main(String[] args) throws Exception {
        String store = System.getProperty("store", "file");
        int senders = Integer.getInteger("senders", 4), rounds = Integer.getInteger("rounds", 15), pause = Integer.getInteger("pause", 500);
        boolean quiet = Boolean.getBoolean("quiet"); // control: nothing is being sent while the connection drops
        int bad = 0, done = 0;
        int undelivered = 0;
        try (var fix = new Fix(store)) {
            for (int round = 0; round < rounds; round++) {
                var stop = new AtomicBoolean();
                var threads = new ArrayList<Thread>();
                for (int t = 0; t < senders; t++) {
                    int me = t, r = round;
                    var thread = new Thread(() -> {
                        for (int n = 0; !stop.get(); n++) {
                            fix.session(fix.clientId).send(Fix.order(r + "-" + me + "-" + n));
                            for (long next = System.nanoTime() + pause * 1000L; System.nanoTime() < next; ) Thread.onSpinWait();
                        }
                    });
                    threads.add(thread);
                }
                if (!quiet) threads.forEach(Thread::start);
                Thread.sleep(300);
                fix.session(fix.serverId).disconnect("probe", false);
                Thread.sleep(50);
                stop.set(true);
                if (!quiet) for (var t : threads) t.join();
                done++;
                try {
                    fix.awaitLogon(20);
                } catch (AssertionError e) {
                    System.out.println("RESULT round " + round + ": did not log on again: " + e.getMessage());
                    bad++;
                    break;
                }
                var sent = new HashSet<String>();
                for (int k = 0; k < 200; k++) {
                    String id = "after" + round + "-" + k;
                    fix.session(fix.clientId).send(Fix.order(id));
                    sent.add(id);
                }
                var missing = Fix.missing(sent, fix.server, 5);
                undelivered += undelivered(fix);
                String store1 = check(fix);
                if (store1 != null) {
                    System.out.println("RESULT round " + round + ": client store " + store1);
                    // the counterparty asks for everything again, as it does after any gap
                    fix.session(fix.serverId).setNextTargetMsgSeqNum(1);
                    fix.session(fix.serverId).disconnect("probe gap", false);
                    Thread.sleep(8000);
                    var more = new HashSet<String>();
                    for (int k = 0; k < 50; k++) {
                        String id = "gap" + round + "-" + k;
                        fix.session(fix.clientId).send(Fix.order(id));
                        more.add(id);
                    }
                    System.out.println("RESULT   after a resend request: " + Fix.missing(more, fix.server, 8).size() + " of 50 new orders never arrived, logged on " + fix.loggedOn()
                            + ", logons " + fix.server.logons);
                    bad++;
                    break;
                }
                if (!missing.isEmpty() || !fix.loggedOn()) {
                    System.out.println("RESULT round " + round + ": " + missing.size() + " of 200 sent after the reconnect never arrived, logged on " + fix.loggedOn()
                            + ", client next sender " + fix.session(fix.clientId).getExpectedSenderNum() + ", server expects " + fix.session(fix.serverId).getExpectedTargetNum());
                    bad++;
                    break;
                }
            }
            System.out.println("RESULT store=" + store + " quiet=" + quiet + " rounds=" + done + " bad=" + bad + " logons=" + fix.server.logons + " errors logged " + fix.errors.size()
                    + ", of them from the store " + fix.errors.stream().filter(e -> e.contains("MessageStore")).count() + ", stored orders that never arrived " + undelivered);
            fix.errors.stream().map(e -> e.length() > 200 ? e.substring(0, 200) : e).filter(e -> !e.contains("Disconnecting")).distinct().limit(8)
                    .forEach(e -> System.out.println("RESULT   " + e));
        }
        System.exit(0);
    }
}
