package com.example;

import java.sql.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers create and close statements on ONE shared Calcite connection; counts the SQL or driver failures. */
class SharedConnectionTest {
    static Connection c;
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll static void start() throws Exception { c = Cal.open(new Cal.Hr(1000)); }

    @AsyncTest(threads = 8, invocations = 300, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void query() {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("select count(*) from hr.emps where dept = 3")) {
            rs.next(); if (rs.getLong(1) == 100) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Throwable e) { failed.incrementAndGet(); }
    }

    @AfterAll static void report() throws Exception { c.close(); System.out.println("RESULT right=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
