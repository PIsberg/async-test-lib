package com.example;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.snmp4j.PDU;
import org.snmp4j.smi.OID;
import org.snmp4j.util.DefaultPDUFactory;
import org.snmp4j.util.TableEvent;
import org.snmp4j.util.TableUtils;

/**
 * Reads a 200 row table with {@link TableUtils} from an agent whose replies arrive around the retry timer, and checks every
 * result. {@code -Dfrom=95 -Dto=105 -Dtables=200}; {@code -Dfrom=20 -Dto=30} is the control.
 */
public final class Table {
    public static void main(String[] args) throws Exception {
        int from = Integer.getInteger("from", 95);
        int to = Integer.getInteger("to", 105);
        int tables = Integer.getInteger("tables", 200);
        var net = new Net(from, to);
        var utils = new TableUtils(net.client, new DefaultPDUFactory(PDU.GETBULK));
        utils.setMaxNumRowsPerPDU(10);
        Map<String, LongAdder> outcomes = new ConcurrentHashMap<>();
        var workers = new Thread[8];
        for (int w = 0; w < workers.length; w++) {
            workers[w] = new Thread(() -> {
                for (int i = 0; i < tables / 8; i++) {
                    List<TableEvent> rows = utils.getTable(net.target(100, 5),
                            new OID[] {new OID(Net.TABLE).append(1), new OID(Net.TABLE).append(2)}, null, null);
                    var seen = new HashSet<OID>();
                    int duplicates = 0;
                    String error = null;
                    for (TableEvent row : rows) {
                        if (row.isError()) error = row.getErrorMessage();
                        else if (!seen.add(row.getIndex())) duplicates++;
                    }
                    String outcome = error != null ? "error: " + error + (seen.size() == Net.ROWS ? "" : " (partial)")
                            : duplicates > 0 ? "duplicate rows, no error" : seen.size() != Net.ROWS ? "short table, no error" : "complete";
                    outcomes.computeIfAbsent(outcome, k -> new LongAdder()).increment();
                }
            });
            workers[w].start();
        }
        for (var w : workers) w.join();
        System.out.println("RESULT reply after " + from + " to " + to + " ms, timeout 100 ms, 5 retries, " + tables + " table reads: " + outcomes);
        System.exit(0);
    }
}
