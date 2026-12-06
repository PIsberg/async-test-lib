package com.example;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.snmp4j.PDU;
import org.snmp4j.Snmp;
import org.snmp4j.event.ResponseEvent;
import org.snmp4j.event.ResponseListener;
import org.snmp4j.smi.Address;

/**
 * Asynchronous GETs whose listener cancels the request on its first callback, as the library's documentation asks. Is the
 * listener called again after cancel() has returned? {@code -Dfrom=90 -Dto=110} puts the reply around the 100 ms retry
 * timer, {@code -Dfrom=20 -Dto=30} well before it (control).
 */
public final class Cancel {
    public static final class Once implements ResponseListener {
        final LongAdder afterCancelResponse;
        final LongAdder afterCancelTimeout;
        final LongAdder first;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        final java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        Once(LongAdder first, LongAdder response, LongAdder timeout) {
            this.first = first;
            this.afterCancelResponse = response;
            this.afterCancelTimeout = timeout;
        }

        @Override
        public <A extends Address> void onResponse(ResponseEvent<A> event) {
            calls.add(event.getResponse() == null ? "timeout" : "response");
            if (cancelled.get()) {
                (event.getResponse() == null ? afterCancelTimeout : afterCancelResponse).increment();
                return;
            }
            ((Snmp) event.getSource()).cancel(event.getRequest(), this);
            cancelled.set(true);
            first.increment();
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("from", 90), Integer.getInteger("to", 110), Integer.getInteger("requests", 2000)));
        System.exit(0);
    }

    public static String run(int from, int to, int requests) throws Exception {
        int retries = Integer.getInteger("retries", 2);
        var net = new Net(from, to);
        var first = new LongAdder();
        var again = new LongAdder();
        var timeout = new LongAdder();
        var listeners = new ArrayList<Once>();
        for (int i = 0; i < requests; i++) {
            var listener = new Once(first, again, timeout);
            listeners.add(listener);
            net.client.send(Net.get(i), net.target(100, retries), null, listener);
            if (i % 20 == 19) Thread.sleep(10);
        }
        Thread.sleep(2000);
        long both = listeners.stream().filter(l -> l.calls.contains("response") && l.calls.contains("timeout")).count();
        long timeoutFirst = listeners.stream().filter(l -> l.calls.size() > 1 && l.calls.get(0).equals("timeout") && l.calls.contains("response")).count();
        String result = "reply after " + from + " to " + to + " ms, timeout 100 ms, " + retries + " retries, " + requests + " requests: told both response and timeout=" + both + " (timeout first " + timeoutFirst + "), first callback=" + first
                + ", called again after cancel() returned: with a response=" + again + ", with a timeout=" + timeout
                + ", still pending=" + net.client.getPendingAsyncRequestCount() + "/" + net.client.getPendingSyncRequestCount()
                + ", GETs at the agent=" + net.requestsSeenByAgent;
        net.client.close();
        net.agent.close();
        return result;
    }
}
