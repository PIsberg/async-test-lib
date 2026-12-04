package com.example;

import static com.example.Cluster.bytes;

import com.alipay.sofa.jraft.Status;
import com.alipay.sofa.jraft.rhea.options.RocksDBOptions;
import com.alipay.sofa.jraft.rhea.storage.*;
import java.nio.file.Files;

/** No cluster: two operations on one key handed to RocksRawKVStore as the state machine hands it a batch. */
public final class Direct {
    public static void main(String[] args) throws Exception {
        for (BatchRawKVStore<?> store : new BatchRawKVStore<?>[] {rocks(), memory()}) {
            String name = store.getClass().getSimpleName();
            store.put(bytes("k"), bytes("start"), done());
            KVStateOutputList cas = KVStateOutputList.newInstance();
            Result a = done(), b = done();
            cas.add(KVState.of(KVOperation.createCompareAndPut(bytes("k"), bytes("start"), bytes("A")), a));
            cas.add(KVState.of(KVOperation.createCompareAndPut(bytes("k"), bytes("start"), bytes("B")), b));
            store.batchCompareAndPut(cas);
            System.out.println("RESULT " + name + " compareAndPut(start->A), compareAndPut(start->B): " + a.getData() + ", " + b.getData() + "; value=" + get(store, "k"));

            KVStateOutputList pia = KVStateOutputList.newInstance();
            Result c = done(), d = done();
            pia.add(KVState.of(KVOperation.createPutIfAbsent(bytes("p"), bytes("A")), c));
            pia.add(KVState.of(KVOperation.createPutIfAbsent(bytes("p"), bytes("B")), d));
            store.batchPutIfAbsent(pia);
            System.out.println("RESULT " + name + " putIfAbsent(A), putIfAbsent(B): previous " + text(c) + ", " + text(d) + "; value=" + get(store, "p"));

            store.put(bytes("g"), bytes("start"), done());
            KVStateOutputList gap = KVStateOutputList.newInstance();
            Result e = done(), f = done();
            gap.add(KVState.of(KVOperation.createGetAndPut(bytes("g"), bytes("A")), e));
            gap.add(KVState.of(KVOperation.createGetAndPut(bytes("g"), bytes("B")), f));
            store.batchGetAndPut(gap);
            System.out.println("RESULT " + name + " getAndPut(A), getAndPut(B): previous " + text(e) + ", " + text(f) + "; value=" + get(store, "g"));
        }
        System.exit(0);
    }

    static final class Result extends BaseKVStoreClosure {
        @Override
        public void run(Status status) {}
    }

    static Result done() {
        return new Result();
    }

    static String text(Result r) {
        return Cluster.string((byte[]) r.getData());
    }

    static String get(BatchRawKVStore<?> store, String key) {
        Result r = done();
        store.get(bytes(key), false, r);
        return text(r);
    }

    static BatchRawKVStore<?> rocks() throws Exception {
        RocksRawKVStore store = new RocksRawKVStore("direct");
        RocksDBOptions options = new RocksDBOptions();
        options.setDbPath(Files.createTempDirectory("direct").toString());
        if (!store.init(options)) throw new IllegalStateException("rocks");
        return store;
    }

    static BatchRawKVStore<?> memory() {
        MemoryRawKVStore store = new MemoryRawKVStore();
        if (!store.init(new com.alipay.sofa.jraft.rhea.options.MemoryDBOptions())) throw new IllegalStateException("memory");
        return store;
    }
}
