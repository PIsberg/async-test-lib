package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code ServiceLoader} walked through an {@code Iterable} reaches the collection hooks, not its own,
 * and still feeds {@code SHARED_SERVICE_LOADER} (#2239). The two threads take turns, so nothing races.
 */
class AgentServiceLoaderAsIterableTest {

    private final ExecutorService one = Executors.newSingleThreadExecutor();
    private final ExecutorService two = Executors.newSingleThreadExecutor();

    @BeforeEach
    void install() throws Exception {
        AsyncTestContext run = new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.SHARED_SERVICE_LOADER}).build());
        AsyncTestContext.install(run);
        one.submit(() -> AsyncTestContext.lend(run)).get();
        two.submit(() -> AsyncTestContext.lend(run)).get();
    }

    @AfterEach
    void uninstall() {
        one.shutdownNow();
        two.shutdownNow();
        AsyncTestContext.uninstall();
    }

    private List<Violation> findingsAfterBoth(Runnable walk) throws Exception {
        one.submit(walk).get();
        two.submit(walk).get();
        return AsyncTestContext.sharedServiceLoaderDetector().analyze().structuredViolations;
    }

    @SuppressWarnings("unchecked") // the erased shape woven code calls the hook with
    private static Iterable<Object> loader() {
        return (Iterable<Object>) (Iterable<?>) ServiceLoader.load(FileSystemProvider.class);
    }

    private static void assertOneFindingThrough(String operation, List<Violation> found) {
        assertEquals(1, found.size(), found::toString);
        assertEquals(operation, found.get(0).attributes().get("operations"));
    }

    @Test
    void anIteratorTakenThroughTheInterface() throws Exception {
        Iterable<Object> shared = loader();
        assertOneFindingThrough("iterator", findingsAfterBoth(
                () -> assertTrue(AgentCollectionHooks.iterableIterator(shared).hasNext())));
    }

    @Test
    void aForEach() throws Exception {
        Iterable<Object> shared = loader();
        assertOneFindingThrough("forEach", findingsAfterBoth(() -> {
            List<Object> providers = new ArrayList<>();
            AgentCollectionHooks.iterableForEach(shared, providers::add);
            assertFalse(providers.isEmpty(), "the hook made the call");
        }));
    }

    @Test
    void aLoaderPerThreadAndASharedListAreSilent() throws Exception {
        List<Object> list = List.of("jar");
        assertTrue(findingsAfterBoth(() -> {
            AgentCollectionHooks.iterableIterator(loader());
            AgentCollectionHooks.iterableIterator(list);
        }).isEmpty());
    }
}
