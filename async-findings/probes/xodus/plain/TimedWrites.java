import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import jetbrains.exodus.bindings.IntegerBinding;
import jetbrains.exodus.bindings.StringBinding;
import jetbrains.exodus.env.Environment;
import jetbrains.exodus.env.Environments;
import jetbrains.exodus.env.Store;
import jetbrains.exodus.env.StoreConfig;

/**
 * Xodus only, no agent: 8 threads each make 500 retried read-modify-write transactions on one key.
 * Prints the total, the elapsed time and the longest single transaction.
 */
public class TimedWrites {
    public static void main(String[] args) throws Exception {
        for (int run = 0; run < 3; run++) {
            Environment env = Environments.newInstance(Files.createTempDirectory("xodus-plain").toString());
            Store store = env.computeInTransaction(t -> env.openStore("c", StoreConfig.WITHOUT_DUPLICATES, t));
            env.executeInTransaction(t -> store.put(t, StringBinding.stringToEntry("total"), IntegerBinding.intToEntry(0)));
            AtomicLong longest = new AtomicLong();
            List<Thread> threads = new ArrayList<>();
            long begin = System.nanoTime();
            for (int i = 0; i < 8; i++) {
                Thread thread = new Thread(() -> {
                    for (int n = 0; n < 500; n++) {
                        long start = System.nanoTime();
                        env.executeInTransaction(t -> {
                            int v = IntegerBinding.entryToInt(store.get(t, StringBinding.stringToEntry("total")));
                            store.put(t, StringBinding.stringToEntry("total"), IntegerBinding.intToEntry(v + 1));
                        });
                        longest.accumulateAndGet(System.nanoTime() - start, Math::max);
                    }
                });
                threads.add(thread);
                thread.start();
            }
            for (Thread thread : threads) thread.join();
            long ms = (System.nanoTime() - begin) / 1_000_000;
            int total = env.computeInReadonlyTransaction(t -> IntegerBinding.entryToInt(store.get(t, StringBinding.stringToEntry("total"))));
            System.out.println("RESULT total=" + total + " of 4000, " + ms + " ms, longest transaction " + longest.get() / 1_000_000 + " ms");
            env.close();
        }
        System.exit(0);
    }
}
