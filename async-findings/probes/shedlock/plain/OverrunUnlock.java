import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Agent-free, library-free repro (ShedLock and H2 only), one thread. A overruns lockAtMostFor, B
 * takes the lock for a minute, A finishes and unlocks, and C can take the lock while B still holds it.
 */
public class OverrunUnlock {
    public static void main(String[] args) throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:overrun;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table shedlock(name varchar(64) primary key, lock_until timestamp(3) not null, "
                    + "locked_at timestamp(3) not null, locked_by varchar(255) not null)");
        }
        var provider = new JdbcTemplateLockProvider(new JdbcTemplate(ds));
        var a = provider.lock(config(Duration.ofMillis(100)));
        Thread.sleep(300);
        var b = provider.lock(config(Duration.ofSeconds(60)));
        System.out.println("A took it: " + a.isPresent() + ", B took it after A's lockAtMostFor passed: " + b.isPresent());
        System.out.println("C while B holds it, before A unlocks: " + provider.lock(config(Duration.ofSeconds(60))).isPresent());
        a.orElseThrow().unlock();
        System.out.println("C while B holds it, after A unlocks: " + provider.lock(config(Duration.ofSeconds(60))).isPresent());
    }

    static LockConfiguration config(Duration atMost) {
        return new LockConfiguration(Instant.now(), "job", atMost, Duration.ZERO);
    }
}
