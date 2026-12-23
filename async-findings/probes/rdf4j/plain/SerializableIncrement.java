import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.sail.nativerdf.NativeStore;

/**
 * 8 threads x 50 SERIALIZABLE read-then-write increments of one counter on a NativeStore. A transaction that
 * throws (SailConflictException) is rolled back and run again, so the counter must end at 400. No async-test-lib.
 * Run from probes/rdf4j: mvn dependency:build-classpath -Drdf4j.version=6.2.0-M4 -Dmdep.outputFile=target/cp.txt, then
 * java --enable-native-access=ALL-UNNAMED -cp "$(cat target/cp.txt)" plain/SerializableIncrement.java
 * 2026-12-06, JDK 25, Windows: 6.2.0-M4 counter 233, 297, 221; 6.1.0 counter 400, 400.
 */
public class SerializableIncrement {
    static final ValueFactory VF = SimpleValueFactory.getInstance();
    static final IRI COUNTER = VF.createIRI("urn:x:counter"), VALUE = VF.createIRI("urn:x:value");

    public static void main(String[] args) throws Exception {
        SailRepository repo = new SailRepository(new NativeStore(Files.createTempDirectory("native").toFile()));
        repo.init();
        try (RepositoryConnection c = repo.getConnection()) {
            c.add(COUNTER, VALUE, VF.createLiteral(0L));
        }
        AtomicInteger committed = new AtomicInteger(), conflicts = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 8; t++) futures.add(pool.submit(() -> {
            for (int i = 0; i < 50; i++) {
                while (true) {
                    try (RepositoryConnection c = repo.getConnection()) {
                        c.begin(IsolationLevels.SERIALIZABLE);
                        try {
                            long v = values(c).get(0);
                            c.remove(COUNTER, VALUE, VF.createLiteral(v));
                            c.add(COUNTER, VALUE, VF.createLiteral(v + 1));
                            c.commit();
                            committed.incrementAndGet();
                            break;
                        } catch (Exception e) {
                            if (c.isActive()) c.rollback();
                            conflicts.incrementAndGet();
                        }
                    }
                }
            }
            return null;
        }));
        for (Future<?> f : futures) f.get();
        pool.shutdown();
        try (RepositoryConnection c = repo.getConnection()) {
            System.out.println("commits that returned=" + committed + ", retried after an exception=" + conflicts + ", counter=" + values(c));
        }
        repo.shutDown();
    }

    static List<Long> values(RepositoryConnection c) {
        List<Long> out = new ArrayList<>();
        try (var statements = c.getStatements(COUNTER, VALUE, null)) {
            statements.forEach(s -> out.add(((Literal) s.getObject()).longValue()));
        }
        return out;
    }
}
