package com.example;

import jakarta.jms.*;
import java.net.ServerSocket;
import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.apache.activemq.artemis.core.settings.impl.AddressFullMessagePolicy;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.apache.qpid.jms.JmsConnectionFactory;

/**
 * The same question against ActiveMQ Artemis over AMQP: a transacted qpid-jms producer sends 10 messages to an address
 * that holds 5 and has the FAIL policy. -Dsync=true sets jms.forceSyncSend.
 */
public final class ArtemisReject {
    public static void main(String[] args) throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Configuration config = new ConfigurationImpl()
                .setPersistenceEnabled(false)
                .setSecurityEnabled(false)
                .addAcceptorConfiguration("amqp", "tcp://127.0.0.1:" + port + "?protocols=AMQP");
        config.addAddressSetting("capped", new AddressSettings()
                .setMaxSizeMessages(5)
                .setAddressFullMessagePolicy(AddressFullMessagePolicy.FAIL));
        EmbeddedActiveMQ broker = new EmbeddedActiveMQ().setConfiguration(config).start();
        String options = Boolean.getBoolean("sync") ? "?jms.forceSyncSend=true" : "";
        try (Connection c = new JmsConnectionFactory("amqp://127.0.0.1:" + port + options).createConnection()) {
            c.start();
            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
            Queue q = s.createQueue("capped");
            MessageConsumer consumer = s.createConsumer(q);
            MessageProducer p = s.createProducer(q);
            p.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
            int sent = 0;
            String outcome = "commit returned";
            try {
                for (int i = 0; i < 10; i++) {
                    p.send(s.createTextMessage("m" + i));
                    sent++;
                }
                s.commit();
            } catch (JMSException e) {
                outcome = e.getClass().getSimpleName() + ": " + e.getMessage();
                try {
                    s.rollback();
                } catch (JMSException r) {
                    System.out.println("RESULT rollback threw " + r.getMessage());
                }
            }
            int got = 0;
            while (consumer.receive(700) != null) got++;
            s.commit();
            System.out.println("RESULT Artemis, 10 transacted sends to an address that holds 5: sends returned " + sent + "; " + outcome + "; delivered " + got);
        }
        broker.stop();
        System.exit(0);
    }
}
