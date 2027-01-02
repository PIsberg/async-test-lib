package se.deversity.asynctest.diagnostics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AgentCopyHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A copy is a read of its source (#2374), whether a constructor, a {@code copyOf}, an {@code addAll} or a {@code putAll}
 * makes it. {@code GuardedHandOffHooksTest} covers what the copy takes over from whoever filled the source.
 */
class AgentCopyHooksTest {

    private static final String ONE_READ = "reads: 1 from 1 thread(s), writes: 0 from 0 thread(s)";
    private static final String ONE_WRITE = "reads: 0 from 0 thread(s), writes: 1 from 1 thread(s)";

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectSharedCollections(true).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    private static Map<String, String> activity() {
        return AsyncTestContext.sharedCollectionDetector().analyze().collectionActivity;
    }

    @Test
    @DisplayName("a copy reads its source once, and does not touch the copy")
    void aCopyReadsItsSource() {
        List<Object> source = new ArrayList<>(List.of("one"));
        AgentCopyHooks.copying(source);
        AgentCopyHooks.copied(source, new LinkedList<>(source));

        assertEquals(Map.of("java.util.ArrayList", ONE_READ), activity());
    }

    @Test
    @DisplayName("an addAll and a putAll read their source and write the receiver")
    void addAllAndPutAllReadTheirSource() {
        AgentCollectionHooks.collectionAddAll(new LinkedList<>(), new ArrayList<>(List.of("one")));
        assertEquals(Map.of("java.util.ArrayList", ONE_READ, "java.util.LinkedList", ONE_WRITE), activity());

        AsyncTestContext.uninstall();
        install();
        AgentCollectionHooks.mapPutAll(new TreeMap<>(), new HashMap<>(Map.of("k", "v")));
        assertEquals(Map.of("java.util.HashMap", ONE_READ, "java.util.TreeMap", ONE_WRITE), activity());
    }

    @Test
    @DisplayName("a null source is the constructor's to refuse")
    void aNullSourceIsNoneOfItsBusiness() {
        assertDoesNotThrow(() -> AgentCopyHooks.copying(null));
        assertDoesNotThrow(() -> AgentCopyHooks.copied(null, List.of()));
        assertEquals(Map.of(), activity());
    }
}
