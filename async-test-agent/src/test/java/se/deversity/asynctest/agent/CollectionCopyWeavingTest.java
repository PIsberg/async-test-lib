package se.deversity.asynctest.agent;

import com.example.agentfixture.CollectionCopyBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A copy made with a constructor or {@code copyOf} reads every element of its source, inside {@code java.util} where
 * nothing is woven. So it is a read of a shared collection that races with a write under a lock the copy does not take,
 * and what it takes out of a container that hands its elements over is ordered after whoever put it in.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class CollectionCopyWeavingTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("an object used out of a copy of a concurrent container is ordered after the thread that put it in")
    void aCopyOfAConcurrentContainerOrders() throws InterruptedException {
        Map<String, ToIntFunction<CollectionCopyBean>> copies = new LinkedHashMap<>();
        copies.put("new ArrayList(queue)", CollectionCopyBean::useACopyOfTheQueue);
        copies.put("new ArrayDeque(list)", CollectionCopyBean::useADequeMadeOfTheList);
        copies.put("List.copyOf(list)", CollectionCopyBean::useAnImmutableCopyOfTheList);
        copies.put("Set.copyOf(map.values())", CollectionCopyBean::useASetMadeOfTheValues);
        copies.put("new TreeMap(map)", CollectionCopyBean::useACopyOfTheMap);
        copies.put("Map.copyOf(map)", CollectionCopyBean::useAnImmutableCopyOfTheMap);
        copies.put("a copy of a copy", CollectionCopyBean::useANestedCopy);
        assertEquals(List.of(), reportedOf(copies, CollectionCopyBean::publish));
    }

    @Test
    @DisplayName("so is one used out of a copy of a plain container, made under the lock it was put in under")
    void aCopyMadeUnderTheLockOrders() throws InterruptedException {
        Map<String, ToIntFunction<CollectionCopyBean>> copies = new LinkedHashMap<>();
        copies.put("new ArrayList(list)", CollectionCopyBean::useACopyMadeUnderTheLock);
        copies.put("new ArrayList(map.values())", CollectionCopyBean::useACopyOfTheValuesMadeUnderTheLock);
        assertEquals(List.of(), reportedOf(copies, CollectionCopyBean::store));
    }

    @Test
    @DisplayName("one used out of a copy made without that lock keeps its finding")
    void aCopyMadeWithoutTheLockDoesNot() throws InterruptedException {
        assertEquals(List.of("no lock"), reportedOf(Map.of("no lock", CollectionCopyBean::useACopyMadeWithoutTheLock),
                CollectionCopyBean::store));
    }

    @Test
    @DisplayName("a copy made without the lock the writer holds is a read that races with the write")
    void aCopyIsARead() throws InterruptedException {
        Map<String, ToIntFunction<CollectionCopyBean>> copies = new LinkedHashMap<>();
        copies.put("new ArrayList(list)", CollectionCopyBean::copyTheList);
        copies.put("List.copyOf(list)", CollectionCopyBean::copyTheListWithCopyOf);
        copies.put("super(list)", CollectionCopyBean::copyTheListIntoASubclass);
        copies.put("addAll(list)", CollectionCopyBean::addTheListToAnother);
        copies.put("new HashMap(map)", CollectionCopyBean::copyTheMap);
        copies.put("putAll(map)", CollectionCopyBean::putTheMapIntoAnother);
        assertEquals(new ArrayList<>(copies.keySet()), sharedOf(copies));
    }

    @Test
    @DisplayName("a copy made under that lock is not reported")
    void aCopyUnderTheLockIsFine() throws InterruptedException {
        Map<String, ToIntFunction<CollectionCopyBean>> copies = new LinkedHashMap<>();
        copies.put("new ArrayList(list)", CollectionCopyBean::copyTheListUnderTheLock);
        copies.put("Map.copyOf(map)", CollectionCopyBean::copyTheMapUnderTheLock);
        assertEquals(List.of(), sharedOf(copies));
    }

    /** {@return the names of {@code copies} after which the item's {@code uses} is reported} */
    private static List<String> reportedOf(Map<String, ToIntFunction<CollectionCopyBean>> copies,
            Consumer<CollectionCopyBean> writer) throws InterruptedException {
        List<String> reported = new ArrayList<>();
        for (Map.Entry<String, ToIntFunction<CollectionCopyBean>> copy : copies.entrySet()) {
            CollectionCopyBean bean = new CollectionCopyBean();
            AtomicityValidator validator = new AtomicityValidator();
            Set<Long> workers = ConcurrentHashMap.newKeySet();
            int[] uses = new int[1];
            try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
                inTurn(workers, () -> writer.accept(bean), () -> uses[0] = copy.getValue().applyAsInt(bean));
                TelemetryRegistry.flush();
            }
            assertEquals(2, uses[0], copy.getKey() + ": the reader got the writer's item, or nothing was measured");
            if (validator.analyzeAtomicity().unsafeFieldAccesses.stream().anyMatch(f -> f.contains("uses"))) {
                reported.add(copy.getKey());
            }
        }
        return reported;
    }

    /** {@return the names of {@code copies} that are reported as racing with a write under the bean's monitor} */
    private static List<String> sharedOf(Map<String, ToIntFunction<CollectionCopyBean>> copies)
            throws InterruptedException {
        List<String> reported = new ArrayList<>();
        for (Map.Entry<String, ToIntFunction<CollectionCopyBean>> copy : copies.entrySet()) {
            CollectionCopyBean bean = new CollectionCopyBean();
            AsyncTestContext context =
                    new AsyncTestContext(AsyncTestConfig.builder().detectSharedCollections(true).build());
            int[] sizes = new int[1];
            inTurn(ConcurrentHashMap.newKeySet(), () -> in(context, bean::store),
                    () -> in(context, () -> sizes[0] = copy.getValue().applyAsInt(bean)));
            assertEquals(1, sizes[0], copy.getKey() + ": the copy has the writer's item, or nothing was measured");
            in(context, () -> {
                if (AsyncTestContext.sharedCollectionDetector().analyze().hasIssues()) {
                    reported.add(copy.getKey());
                }
            });
        }
        return reported;
    }

    private static void in(AsyncTestContext context, Runnable body) {
        AsyncTestContext.install(context);
        try {
            body.run();
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** Runs the writer to completion, then the reader, on two threads that nothing woven orders. */
    private static void inTurn(Set<Long> workers, Runnable writer, Runnable reader) throws InterruptedException {
        List<Throwable> thrown = new ArrayList<>();
        for (Runnable body : List.of(writer, reader)) {
            Thread thread = new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                body.run();
            }, "copy-worker");
            thread.setUncaughtExceptionHandler((ended, failure) -> thrown.add(failure));
            thread.start();
            thread.join(10_000);
            assertTrue(!thread.isAlive(), "the worker did not finish");
        }
        assertEquals(List.of(), thrown);
    }
}
