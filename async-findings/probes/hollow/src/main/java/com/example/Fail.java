package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.api.producer.fs.HollowFilesystemPublisher;
import com.netflix.hollow.api.producer.validation.ValidationResult;
import com.netflix.hollow.api.producer.validation.ValidatorListener;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import com.netflix.hollow.core.read.engine.object.HollowObjectTypeReadState;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * No async-test-lib. Some cycles fail: the publisher throws on a blob, a validator rejects, or population throws.
 * Hollow rolls such a cycle back. A consumer that follows the successful versions must always see exactly their data,
 * and so must a consumer started afresh. -Dreshard=true -Dswing=true also changes the shard count on the way.
 */
public final class Fail {
    static final int CYCLES = Integer.getInteger("cycles", 120);

    public static void main(String[] args) throws Exception {
        for (String how : args.length > 0 ? args : new String[] {"publish", "validate", "populate"}) {
            for (int seed = 1; seed <= Integer.getInteger("seeds", 3); seed++) {
                run(how, seed);
            }
        }
        System.exit(0);
    }

    static void run(String how, int seed) throws Exception {
        Path dir = Data.dir();
        Random random = new Random(seed);
        AtomicBoolean fail = new AtomicBoolean();
        AtomicInteger blob = new AtomicInteger(), failAt = new AtomicInteger();
        var files = new HollowFilesystemPublisher(dir);
        HollowProducer.Publisher publisher = new HollowProducer.Publisher() {
            @Override
            public void publish(HollowProducer.Blob b) {
                if (how.equals("publish") && fail.get() && blob.getAndIncrement() == failAt.get()) {
                    throw new IllegalStateException("publish failed on " + b.getType());
                }
                files.publish(b);
            }
        };
        HollowProducer.Builder<?> builder = HollowProducer.withPublisher(publisher).withNumStatesBetweenSnapshots(0);
        if (Boolean.getBoolean("reshard")) builder.withTypeResharding(true).withTargetMaxTypeShardSize(Long.getLong("shardSize", 4096));
        if (Boolean.getBoolean("partitioned")) builder.withPartitionedOrdinalMap(true);
        if (Boolean.getBoolean("holeFill")) builder.withFocusHoleFillInFewestShards(true);
        builder.withValidator(new ValidatorListener() {
            @Override
            public String getName() {
                return "sometimes";
            }

            @Override
            public ValidationResult onValidate(HollowProducer.ReadState state) {
                return how.equals("validate") && fail.get() ? ValidationResult.from(this).failed("no") : ValidationResult.from(this).passed();
            }
        });
        boolean incremental = Boolean.getBoolean("incremental");
        HollowProducer producer = incremental ? null : builder.build();
        HollowProducer.Incremental inc = incremental ? builder.buildIncremental() : null;
        if (incremental) inc.initializeDataModel(Data.Movie.class);
        else producer.initializeDataModel(Data.Movie.class);
        HollowConsumer consumer = Data.consumer(dir);
        Map<Integer, Long> model = new TreeMap<>();
        int failedCycles = 0, followWrong = 0, freshWrong = 0, refreshFailed = 0, unexpected = 0;
        Set<Integer> shardCounts = new TreeSet<>();
        List<String> examples = new ArrayList<>();
        for (int c = 1; c <= CYCLES; c++) {
            Map<Integer, Long> next = new TreeMap<>(model);
            int size = Boolean.getBoolean("swing") && random.nextBoolean() ? 12000 : 1000;
            next.keySet().removeIf(id -> id >= size || random.nextInt(10) == 0);
            for (int id = 0; id < size; id++) {
                if (!next.containsKey(id) || random.nextInt(8) == 0) next.put(id, (long) c);
            }
            boolean failing = c > 1 && random.nextInt(3) == 0;
            fail.set(failing);
            blob.set(0);
            failAt.set(random.nextInt(3));
            long version;
            try {
                Map<Integer, Long> before = model;
                version = incremental ? inc.runIncrementalCycle(state -> {
                    for (int id : before.keySet()) {
                        if (!next.containsKey(id)) state.delete(new Data.Movie(id, 0));
                    }
                    int i = 0;
                    for (var e : next.entrySet()) {
                        if (how.equals("populate") && fail.get() && i++ == next.size() / 2) throw new IllegalStateException("populate failed");
                        if (!e.getValue().equals(before.get(e.getKey()))) state.addOrModify(new Data.Movie(e.getKey(), e.getValue()));
                    }
                }) : producer.runCycle(state -> {
                    int i = 0;
                    for (var e : next.entrySet()) {
                        if (how.equals("populate") && fail.get() && i++ == next.size() / 2) throw new IllegalStateException("populate failed");
                        state.add(new Data.Movie(e.getKey(), e.getValue()));
                    }
                });
            } catch (Exception e) {
                failedCycles++;
                if (!failing) {
                    unexpected++;
                    if (examples.size() < 3) examples.add("cycle " + c + " failed although nothing was injected: " + root(e));
                }
                continue;
            }
            model = next;
            try {
                consumer.triggerRefreshTo(version);
                String bad = compare(consumer, model);
                if (bad != null) {
                    followWrong++;
                    if (examples.size() < 5) examples.add("cycle " + c + " follower: " + bad);
                }
                shardCounts.add(((HollowObjectTypeReadState) consumer.getStateEngine().getTypeState("Movie")).numShards());
            } catch (Exception e) {
                refreshFailed++;
                if (examples.size() < 5) examples.add("cycle " + c + " refresh failed: " + root(e));
                consumer = Data.consumer(dir);
            }
            if (c % 5 == 0) {
                try {
                    HollowConsumer fresh = Data.consumer(dir);
                    fresh.triggerRefreshTo(version);
                    if (compare(fresh, model) != null) freshWrong++;
                } catch (Exception e) {
                    freshWrong++;
                    if (examples.size() < 6) examples.add("cycle " + c + " fresh consumer failed: " + root(e));
                }
            }
        }
        System.out.println("RESULT " + (incremental ? "incremental " : "") + how + " seed=" + seed + ": cycles=" + CYCLES + " failed=" + failedCycles + " (not injected " + unexpected + ") follower wrong="
                + followWrong + " refresh failed=" + refreshFailed + " fresh wrong=" + freshWrong + " shards=" + shardCounts + " " + examples);
    }

    static String root(Throwable e) {
        while (e.getCause() != null) e = e.getCause();
        return e + " at " + (e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "?");
    }

    static String compare(HollowConsumer consumer, Map<Integer, Long> model) {
        var index = new HollowPrimaryKeyIndex(consumer.getStateEngine(), "Movie", "id");
        int count = consumer.getStateEngine().getTypeState("Movie").getPopulatedOrdinals().cardinality();
        if (count != model.size()) return "count " + count + "/" + model.size();
        for (var e : model.entrySet()) {
            int ordinal = index.getMatchingOrdinal(e.getKey());
            if (ordinal < 0) return "id " + e.getKey() + " missing";
            String bad = Data.check(consumer, ordinal, e.getKey());
            if (bad != null) return bad;
            long v = new com.netflix.hollow.api.objects.generic.GenericHollowObject(consumer.getStateEngine(), "Movie", ordinal).getLong("version");
            if (v != e.getValue()) return "id " + e.getKey() + " version " + v + " expected " + e.getValue();
        }
        return null;
    }
}
