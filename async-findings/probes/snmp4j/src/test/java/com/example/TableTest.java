package com.example;

import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.snmp4j.PDU;
import org.snmp4j.smi.OID;
import org.snmp4j.util.DefaultPDUFactory;
import org.snmp4j.util.TableEvent;
import org.snmp4j.util.TableUtils;
import se.deversity.asynctest.AsyncTest;

/** Eight threads read tables from an agent that answers every request near the retry timer. No assertion; results counted. */
class TableTest {
    static final Net net;
    static final TableUtils utils;
    static final LongAdder reads = new LongAdder();
    static final LongAdder errors = new LongAdder();
    static final LongAdder wrong = new LongAdder();

    static {
        try {
            net = new Net(95, 105);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        utils = new TableUtils(net.client, new DefaultPDUFactory(PDU.GETBULK));
        utils.setMaxNumRowsPerPDU(10);
    }

    @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 250_000)
    void readTable() {
        List<TableEvent> rows = utils.getTable(net.target(100, 5),
                new OID[] {new OID(Net.TABLE).append(1), new OID(Net.TABLE).append(2)}, null, null);
        var seen = new HashSet<OID>();
        boolean error = false;
        boolean duplicate = false;
        for (TableEvent row : rows) {
            if (row.isError()) error = true;
            else if (!seen.add(row.getIndex())) duplicate = true;
        }
        reads.increment();
        if (error) errors.increment();
        else if (duplicate || seen.size() != Net.ROWS) wrong.increment();
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT table reads=" + reads + " ended in an error=" + errors + " wrong without an error=" + wrong);
    }
}
