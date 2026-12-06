package com.example;

import java.util.ArrayList;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;
import org.snmp4j.PDU;
import org.snmp4j.fluent.SnmpCompletableFuture;

/** The library's own future wrapper, with replies around the timeout. Do the future and its response event agree? */
public final class Futures {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("from", 99), Integer.getInteger("to", 101), Integer.getInteger("requests", 20000)));
        System.exit(0);
    }

    public static String run(int from, int to, int requests) throws Exception {
        var net = new Net(from, to);
        var futures = new ArrayList<SnmpCompletableFuture>();
        for (int i = 0; i < requests; i++) {
            futures.add(SnmpCompletableFuture.send(net.client, net.target(100, 0), Net.get(i)));
            if (i % 20 == 19) Thread.sleep(10);
        }
        Thread.sleep(2000);
        int ok = 0;
        int timedOut = 0;
        int failedButAnswered = 0;
        int succeededButEventSaysTimeout = 0;
        for (var future : futures) {
            boolean answered = future.getResponseEvent() != null && future.getResponseEvent().getResponse() != null;
            try {
                PDU response = future.join();
                ok++;
                if (!answered) succeededButEventSaysTimeout++;
            } catch (CompletionException e) {
                if (!(e.getCause() instanceof TimeoutException)) throw e;
                timedOut++;
                if (answered) failedButAnswered++;
            }
        }
        net.client.close();
        net.agent.close();
        return "SnmpCompletableFuture, reply after " + from + " to " + to + " ms, timeout 100 ms, " + requests + " requests: completed=" + ok
                + " timed out=" + timedOut + "; failed with a timeout but holding a response event with a response=" + failedButAnswered
                + ", completed but holding a timeout event=" + succeededButEventSaysTimeout;
    }
}
