package com.example;

import jakarta.jms.*;
import java.util.ArrayList;
import java.util.List;

/**
 * A transacted producer sends messages of which the broker refuses some. What do send() and commit() say, and what is on
 * the queue afterwards? Cases: a queue with a depth limit and overflowPolicy REJECT, and (memory store only) a persistent
 * message to a durable queue. -Dsync=true makes the client wait for the broker's answer to every send.
 */
public final class RejectInTx {
    public static void main(String[] args) throws Exception {
        String queues = "{'name':'capped','type':'standard','durable':false,'overflowPolicy':'REJECT','maximumQueueDepthMessages':5},"
                + "{'name':'plain','type':'standard','durable':true},"
                + "{'name':'other','type':'standard','durable':false}";
        String options = Boolean.getBoolean("sync") ? "jms.forceSyncSend=true"
                : Boolean.getBoolean("presettle") ? "jms.presettlePolicy.presettleTransactedProducers=true" : "";
        try (Broker broker = new Broker(queues); Connection c = broker.connect(options)) {
            if (Boolean.getBoolean("listener")) {
                c.setExceptionListener(e -> System.out.println("RESULT    ExceptionListener: " + e.getMessage()));
            }
            run(c, "10 messages to a queue that holds 5", "capped", false, true);
            drain(c, "capped");
            run(c, "10 messages to a queue that holds 5, not transacted", "capped", false, false);
            drain(c, "capped");
            if (Broker.STORE.equals("Memory")) {
                run(c, "10 persistent messages to a durable queue", "plain", true, true);
                drain(c, "plain");
            }
            // One transaction over two queues: the first send is acceptable, the later ones overflow.
            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
            var p = s.createProducer(null);
            p.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
            String outcome = "commit returned";
            try {
                p.send(s.createQueue("other"), s.createTextMessage("debit"));
                for (int i = 0; i < 6; i++) p.send(s.createQueue("capped"), s.createTextMessage("credit" + i));
                s.commit();
            } catch (JMSException e) {
                outcome = e.getClass().getSimpleName() + ": " + e.getMessage();
                rollback(s);
            }
            System.out.println("RESULT 1 message to 'other' and 6 to 'capped' (holds 5) in one transaction: " + outcome);
            System.out.println("RESULT    delivered: other " + drain(c, "other") + ", capped " + drain(c, "capped"));
            // The case of QPIDJMS-349: an anonymous producer and a destination that does not exist.
            Session u = c.createSession(true, Session.SESSION_TRANSACTED);
            var anon = u.createProducer(null);
            anon.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
            String result = "commit returned";
            try {
                anon.send(u.createQueue("other"), u.createTextMessage("debit"));
                anon.send(u.createQueue("missing"), u.createTextMessage("credit"));
                u.commit();
            } catch (JMSException e) {
                result = e.getClass().getSimpleName() + ": " + e.getMessage();
                rollback(u);
            }
            System.out.println("RESULT 1 message to 'other' and 1 to a queue that does not exist: " + result);
            System.out.println("RESULT    delivered: other " + drain(c, "other"));
        }
        System.exit(0);
    }

    static void run(Connection c, String what, String queue, boolean persistent, boolean tx) throws Exception {
        Session s = c.createSession(tx, tx ? Session.SESSION_TRANSACTED : Session.AUTO_ACKNOWLEDGE);
        MessageProducer p = s.createProducer(s.createQueue(queue));
        p.setDeliveryMode(persistent ? DeliveryMode.PERSISTENT : DeliveryMode.NON_PERSISTENT);
        int sent = 0;
        String outcome = tx ? "commit returned" : "all sends returned";
        try {
            for (int i = 0; i < 10; i++) {
                p.send(s.createTextMessage("m" + i));
                sent++;
            }
            if (tx) s.commit();
        } catch (JMSException e) {
            outcome = e.getClass().getSimpleName() + ": " + e.getMessage();
            if (tx) rollback(s);
        }
        s.close();
        System.out.println("RESULT " + what + (tx ? ", transacted" : "") + ": sends returned " + sent + "; " + outcome);
        System.out.println("RESULT    delivered: " + drain(c, queue));
    }

    static void rollback(Session s) {
        try {
            s.rollback();
        } catch (JMSException e) {
            System.out.println("RESULT    rollback threw " + e.getMessage());
        }
    }

    static List<String> drain(Connection c, String queue) throws JMSException {
        List<String> got = new ArrayList<>();
        Session s = c.createSession(false, Session.AUTO_ACKNOWLEDGE);
        MessageConsumer m = s.createConsumer(s.createQueue(queue));
        for (Message x = m.receive(700); x != null; x = m.receive(700)) got.add(((TextMessage) x).getText());
        s.close();
        return got;
    }
}
