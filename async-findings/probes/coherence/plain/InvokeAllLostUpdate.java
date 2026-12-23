import com.tangosol.net.CacheFactory;
import com.tangosol.net.NamedCache;
import com.tangosol.util.filter.AlwaysFilter;
import com.tangosol.util.processor.NumberIncrementor;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.*;

/**
 * One storage-enabled member, the shipped coherence-cache-config.xml. 1,000 keys at 0; four threads each call
 * invokeAll(AlwaysFilter, NumberIncrementor +1) 50 times, so every key must end at 200. No async-test-lib.
 * Run from probes/coherence: java -cp "$(cat target/cp.txt)" plain/InvokeAllLostUpdate.java (exit 1 when updates are lost).
 * 2026-12-06, Coherence CE 26.10, JDK 21, Windows: key 878 ended at 50 in 3 of 3 runs.
 */
public class InvokeAllLostUpdate {
    public static void main(String[] args) throws Exception {
        System.setProperty("coherence.wka", "127.0.0.1");
        System.setProperty("coherence.localhost", "127.0.0.1");
        System.setProperty("coherence.ttl", "0");
        System.setProperty("coherence.distributed.localstorage", "true");
        System.setProperty("coherence.cluster", "invokeall-" + ProcessHandle.current().pid());
        System.setProperty("coherence.log.level", "1");
        NamedCache<Integer, Integer> cache = CacheFactory.getCache("counters");
        for (int k = 0; k < 1000; k++) cache.put(k, 0);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CyclicBarrier start = new CyclicBarrier(4);
        Callable<Void> caller = () -> {
            start.await();
            for (int i = 0; i < 50; i++) cache.invokeAll(AlwaysFilter.INSTANCE(), new NumberIncrementor<Integer, Integer, Integer>((String) null, 1, false));
            return null;
        };
        for (Future<Void> f : pool.invokeAll(List.of(caller, caller, caller, caller))) f.get();
        pool.shutdown();
        TreeMap<Integer, Integer> keysByValue = new TreeMap<>();
        for (int k = 0; k < 1000; k++) {
            int v = cache.get(k);
            keysByValue.merge(v, 1, Integer::sum);
            if (v != 200) System.out.println("key " + k + " = " + v + " (expected 200)");
        }
        System.out.println("final value -> number of keys: " + keysByValue);
        CacheFactory.shutdown();
        System.exit(keysByValue.size() == 1 ? 0 : 1);
    }
}
