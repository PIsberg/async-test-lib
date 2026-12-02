package com.example;

import static org.jooq.impl.DSL.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.SQLDialect;
import org.jooq.Table;
import org.jooq.conf.Settings;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One shared Configuration (settings, caches), a fresh DSLContext and connection per body: rendered SQL and results exact. */
class JooqSharedDslProbeTest {
    static final Table<?> T = table(name("t"));
    static final Field<Integer> ID = field(name("id"), Integer.class);
    static final Field<String> V = field(name("v"), String.class);
    Settings settings;
    String refSql; // rendered once on the setup thread, n = 0
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        settings = new Settings().withRenderFormatted(false);
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:jq;DB_CLOSE_DELAY=-1")) {
            DSL.using(c, SQLDialect.H2).execute("create table \"t\"(\"id\" int primary key, \"v\" varchar(40))");
            DSLContext ref = DSL.using(c, SQLDialect.H2, settings);
            refSql = ref.renderInlined(ref.select(ID, V).from(T).where(ID.gt(0).and(V.like("v%"))).orderBy(ID.desc()).limit(3));
        }
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a query threw");
        assertEquals(0, wrong.get(), "SQL text or a result was wrong");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try (Connection c = DriverManager.getConnection("jdbc:h2:mem:jq;DB_CLOSE_DELAY=-1")) {
            DSLContext dsl = DSL.using(c, SQLDialect.H2, settings);
            dsl.insertInto(T, ID, V).values(n, "v" + n).execute();
            String got = dsl.select(V).from(T).where(ID.eq(n)).fetchOne(V);
            if (!("v" + n).equals(got)) wrong.incrementAndGet();
            String sql = dsl.renderInlined(dsl.select(ID, V).from(T).where(ID.gt(n).and(V.like("v%"))).orderBy(ID.desc()).limit(3));
            String want = refSql.replace("> 0", "> " + n);
            if (!sql.equals(want)) { wrong.incrementAndGet(); if (wrong.get() < 3) System.out.println("PROBE sql " + sql); }
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
