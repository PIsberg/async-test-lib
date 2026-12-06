package com.example;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.snmp4j.CommandResponder;
import org.snmp4j.CommandResponderEvent;
import org.snmp4j.CommunityTarget;
import org.snmp4j.PDU;
import org.snmp4j.Snmp;
import org.snmp4j.mp.SnmpConstants;
import org.snmp4j.mp.StatusInformation;
import org.snmp4j.smi.Address;
import org.snmp4j.smi.GenericAddress;
import org.snmp4j.smi.OID;
import org.snmp4j.smi.OctetString;
import org.snmp4j.smi.UdpAddress;
import org.snmp4j.smi.VariableBinding;
import org.snmp4j.transport.DefaultUdpTransportMapping;

/** A client and an agent on loopback, SNMP v2c. The agent answers every GET after a delay drawn from [from, to] ms. */
public final class Net {
    public final Snmp client;
    public final Snmp agent;
    public final UdpAddress agentAddress;
    public final LongAdder requestsSeenByAgent = new LongAdder();
    private final ScheduledExecutorService replies = Executors.newScheduledThreadPool(4, r -> {
        Thread t = new Thread(r, "agent-reply");
        t.setDaemon(true);
        return t;
    });

    public Net(int fromMillis, int toMillis) throws IOException {
        var agentTransport = new DefaultUdpTransportMapping(new UdpAddress("127.0.0.1/0"));
        agent = new Snmp(agentTransport);
        agent.addCommandResponder(new CommandResponder() {
            @Override
            public <A extends Address> void processPdu(CommandResponderEvent<A> event) {
                if (event.getPDU() == null) return;
                int type = event.getPDU().getType();
                if (type != PDU.GET && type != PDU.GETNEXT && type != PDU.GETBULK) return;
                event.setProcessed(true);
                requestsSeenByAgent.increment();
                PDU response = type == PDU.GET ? new PDU(event.getPDU()) : table(event.getPDU());
                response.setType(PDU.RESPONSE);
                long delay = ThreadLocalRandom.current().nextLong(fromMillis * 1000L, toMillis * 1000L + 1);
                replies.schedule(() -> {
                    try {
                        agent.getMessageDispatcher().returnResponsePdu(event.getMessageProcessingModel(), event.getSecurityModel(),
                                event.getSecurityName(), event.getSecurityLevel(), response, event.getMaxSizeResponsePDU(),
                                event.getStateReference(), new StatusInformation());
                    } catch (Exception e) {
                        System.out.println("RESULT agent failed: " + e);
                    }
                }, delay, TimeUnit.MICROSECONDS);
            }
        });
        agent.listen();
        agentAddress = agentTransport.getListenAddress();
        client = new Snmp(new DefaultUdpTransportMapping(new UdpAddress("127.0.0.1/0")));
        client.listen();
    }

    public static final OID TABLE = new OID("1.3.6.1.4.1.99999.1.1");
    public static final int ROWS = 200;
    private static final java.util.TreeMap<OID, Integer> CELLS = new java.util.TreeMap<>();

    static {
        for (int column = 1; column <= 2; column++) {
            for (int row = 1; row <= ROWS; row++) CELLS.put(new OID(TABLE).append(column).append(row), row);
        }
    }

    /** The answer to a GETNEXT or GETBULK over a table of two columns and {@link #ROWS} rows. */
    private static PDU table(PDU request) {
        PDU response = new PDU();
        response.setRequestID(request.getRequestID());
        int repetitions = request.getType() == PDU.GETBULK ? request.getMaxRepetitions() : 1;
        var cursor = new java.util.ArrayList<OID>();
        for (VariableBinding binding : request.getVariableBindings()) cursor.add(binding.getOid());
        for (int r = 0; r < repetitions; r++) {
            for (int i = 0; i < cursor.size(); i++) {
                var next = CELLS.higherEntry(cursor.get(i));
                OID oid = next == null ? cursor.get(i) : next.getKey();
                response.add(next == null ? new VariableBinding(oid, org.snmp4j.smi.Null.endOfMibView)
                        : new VariableBinding(oid, new org.snmp4j.smi.Integer32(next.getValue())));
                cursor.set(i, oid);
            }
        }
        return response;
    }

    public CommunityTarget<Address> target(int timeoutMillis, int retries) {
        var target = new CommunityTarget<Address>(GenericAddress.parse("udp:" + agentAddress.toString()), new OctetString("public"));
        target.setVersion(SnmpConstants.version2c);
        target.setTimeout(timeoutMillis);
        target.setRetries(retries);
        return target;
    }

    public static PDU get(int n) {
        var pdu = new PDU();
        pdu.setType(PDU.GET);
        pdu.add(new VariableBinding(new OID(new int[] {1, 3, 6, 1, 4, 1, 99999, n})));
        return pdu;
    }
}
