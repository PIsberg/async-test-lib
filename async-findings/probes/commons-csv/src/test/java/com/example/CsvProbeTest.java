package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/** Shared immutable CSVFormat constants (documented thread-safe): print then parse must round-trip every record. */
class CsvProbeTest {
    static final CSVFormat[] FORMATS = {CSVFormat.DEFAULT, CSVFormat.EXCEL, CSVFormat.RFC4180, CSVFormat.TDF, CSVFormat.MYSQL, CSVFormat.POSTGRESQL_CSV};
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "print or parse threw");
        assertEquals(0, wrong.get(), "a round trip changed a record");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            CSVFormat f = FORMATS[n % FORMATS.length];
            List<List<String>> rows = new ArrayList<>();
            for (int r = 0; r < 5; r++) rows.add(List.of("id" + n, "v" + r, "plain" + (n + r), "x" + (r * n)));
            StringWriter w = new StringWriter();
            try (CSVPrinter p = new CSVPrinter(w, f)) { for (List<String> row : rows) p.printRecord(row); }
            List<List<String>> back = new ArrayList<>();
            try (CSVParser p = CSVParser.builder().setFormat(f).setReader(new StringReader(w.toString())).get()) {
                for (CSVRecord rec : p) back.add(rec.toList());
            }
            if (!rows.equals(back)) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
