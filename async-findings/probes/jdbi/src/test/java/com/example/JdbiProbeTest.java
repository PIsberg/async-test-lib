package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcConnectionPool;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.mapper.reflect.ConstructorMapper;
import org.jdbi.v3.sqlobject.SqlObjectPlugin;
import org.jdbi.v3.sqlobject.customizer.Bind;
import org.jdbi.v3.sqlobject.customizer.BindList;
import org.jdbi.v3.sqlobject.statement.SqlQuery;
import org.jdbi.v3.sqlobject.statement.SqlUpdate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A shared Jdbi, cold on the first round: SQL objects, templates, argument and row mapping give
 * every caller its own rows, and database-side increments are all applied.
 */
class JdbiProbeTest {
    public record User(int id, String name) {
    }

    public static final class Bean {
        private int id;
        private String name;
        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    public interface Users {
        @SqlQuery("select id, name from users where id = :id")
        @org.jdbi.v3.sqlobject.config.RegisterConstructorMapper(User.class)
        User byId(@Bind("id") int id);

        @SqlQuery("select id, name from users where id in (<ids>) order by id")
        @org.jdbi.v3.sqlobject.config.RegisterBeanMapper(Bean.class)
        List<Bean> in(@BindList("ids") List<Integer> ids);

        @SqlUpdate("update counters set v = v + 1 where id = :id")
        void bump(@Bind("id") int id);
    }

    static final int ROWS = 64;
    static Jdbi jdbi;

    @BeforeAll
    static void start() {
        jdbi = Jdbi.create(JdbcConnectionPool.create("jdbc:h2:mem:jdbi;DB_CLOSE_DELAY=-1", "sa", "")).installPlugin(new SqlObjectPlugin());
        jdbi.useHandle(h -> {
            h.execute("create table users(id int primary key, name varchar(32))");
            h.execute("create table counters(id int primary key, v int)");
            for (int i = 0; i < ROWS; i++) h.execute("insert into users values(?, ?)", i, "user-" + i);
            h.execute("insert into counters values(1, 0)");
        });
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        int v = jdbi.withHandle(h -> h.createQuery("select v from counters where id = 1").mapTo(Integer.class).one());
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " counter=" + v + " errors=" + errors);
        assertEquals(0, errors.get(), "a Jdbi call threw");
        assertEquals(0, wrong.get(), "a caller got another's rows");
        assertEquals(bodies.get(), v, "an increment was lost");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.incrementAndGet();
        int id = n % ROWS;
        int a = n % 30, b = a + 1 + n % 7;
        try {
            Users users = jdbi.onDemand(Users.class);
            User u = users.byId(id);
            if (u.id() != id || !u.name().equals("user-" + id)) wrong.incrementAndGet();
            List<Bean> two = users.in(List.of(a, b));
            if (two.size() != 2 || two.get(0).getId() != a || !two.get(1).getName().equals("user-" + b)) wrong.incrementAndGet();
            List<User> fluent = jdbi.withHandle(h -> h.createQuery("select id, name from users where id = :id")
                    .bind("id", id).map(ConstructorMapper.of(User.class)).list());
            if (fluent.size() != 1 || fluent.get(0).id() != id) wrong.incrementAndGet();
            users.bump(1);
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
