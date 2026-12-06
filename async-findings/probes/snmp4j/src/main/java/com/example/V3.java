package com.example;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.LongAdder;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.PDU;
import org.snmp4j.ScopedPDU;
import org.snmp4j.Snmp;
import org.snmp4j.UserTarget;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.mp.MPv3;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.security.AuthHMAC192SHA256;
import org.snmp4j.security.PrivAES128;
import org.snmp4j.security.SecurityLevel;
import org.snmp4j.security.SecurityProtocols;
import org.snmp4j.security.USM;
import org.snmp4j.security.UsmUser;
import org.snmp4j.smi.Address;
import org.snmp4j.smi.GenericAddress;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/**
 * Many threads use a fresh SNMPv3 manager against one agent at once, so engine discovery and time synchronisation happen
 * while requests are already being sent. {@code -Dthreads=32 -Drounds=100}; {@code -Dwarm=true} sends one request first
 * (control).
 */
public final class V3 {
    static final OctetString NAME = new OctetString("user");
    static final OctetString PASS = new OctetString("password12345");

    static Snmp engine(DefaultUdpTransportMapping transport, USM usm) throws IOException {
        var snmp = new Snmp(transport);
        var dispatcher = snmp.getMessageDispatcher();
        dispatcher.removeMessageProcessingModel(dispatcher.getMessageProcessingModel(SnmpConstants.version3));
        dispatcher.addMessageProcessingModel(new MPv3(usm));
        usm.addUser(new UsmUser(NAME, AuthHMAC192SHA256.ID, PASS, PrivAES128.ID, PASS));
        snmp.listen();
        return snmp;
    }

    static USM usm() {
        return new USM(SecurityProtocols.getInstance().addDefaultProtocols(), new OctetString(MPv3.createLocalEngineID()), 1);
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 32);
        int rounds = Integer.getInteger("rounds", 100);
        boolean warm = Boolean.getBoolean("warm");
        var agentTransport = new DefaultUdpTransportMapping(new UdpAddress("127.0.0.1/0"));
        var agent = engine(agentTransport, usm());
        agent.addCommandResponder(new CommandResponder() {
            @Override
            public <A extends Address> void processPdu(CommandResponderEvent<A> event) {
                if (event.getPDU() == null || event.getPDU().getType() != PDU.GET) return;
                event.setProcessed(true);
                var response = new ScopedPDU((ScopedPDU) event.getPDU());
                response.setType(PDU.RESPONSE);
                try {
                    agent.getMessageDispatcher().returnResponsePdu(event.getMessageProcessingModel(), event.getSecurityModel(),
                            event.getSecurityName(), event.getSecurityLevel(), response, event.getMaxSizeResponsePDU(),
                            event.getStateReference(), new StatusInformation());
                } catch (Exception e) {
                    System.out.println("RESULT agent failed: " + e);
                }
            }
        });
        var address = agentTransport.getListenAddress();
        Map<String, LongAdder> outcomes = new ConcurrentHashMap<>();
        for (int r = 0; r < rounds; r++) {
            var client = engine(new DefaultUdpTransportMapping(new UdpAddress("127.0.0.1/0")), usm());
            var target = new UserTarget<Address>();
            target.setAddress(GenericAddress.parse("udp:" + address));
            target.setVersion(SnmpConstants.version3);
            target.setSecurityName(NAME);
            target.setSecurityLevel(SecurityLevel.AUTH_PRIV);
            target.setTimeout(500);
            target.setRetries(1);
            if (warm) client.send(pdu(), target);
            var go = new CountDownLatch(1);
            var workers = new Thread[threads];
            for (int t = 0; t < threads; t++) {
                workers[t] = new Thread(() -> {
                    String outcome;
                    try {
                        go.await();
                        ResponseEvent<Address> event = client.send(pdu(), target);
                        PDU response = event.getResponse();
                        outcome = response == null ? "timeout" + (event.getError() == null ? "" : " " + event.getError())
                                : response.getType() == PDU.REPORT ? "report " + response.get(0).getOid()
                                : response.getErrorStatus() != 0 ? "error " + response.getErrorStatusText() : "ok";
                    } catch (Exception e) {
                        outcome = e.toString();
                    }
                    outcomes.computeIfAbsent(outcome, k -> new LongAdder()).increment();
                });
                workers[t].start();
            }
            go.countDown();
            for (var w : workers) w.join();
            client.close();
        }
        System.out.println("RESULT " + (warm ? "after one warm-up request (control)" : "fresh manager") + ", " + threads + " threads x " + rounds + " rounds: " + outcomes);
        System.exit(0);
    }

    static ScopedPDU pdu() {
        var pdu = new ScopedPDU();
        pdu.setType(PDU.GET);
        pdu.add(new VariableBinding(new OID("1.3.6.1.2.1.1.1.0")));
        return pdu;
    }
}
