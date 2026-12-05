package com.example;

import com.netflix.hollow.core.read.engine.HollowBlobReader;
import com.netflix.hollow.core.read.engine.HollowReadStateEngine;
import com.netflix.hollow.core.read.HollowBlobInput;
import com.netflix.hollow.core.write.HollowBlobWriter;
import com.netflix.hollow.core.write.HollowWriteStateEngine;
import com.netflix.hollow.core.write.objectmapper.HollowObjectMapper;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** No async-test-lib. THREADS threads give a new HollowObjectMapper its first records, with no initializeTypeState first. */
public final class FirstUse {
    static final int THREADS = 8;
    static final int ROUNDS = Integer.getInteger("rounds", 2000);

    public static void main(String[] args) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        int bad = 0;
        List<String> examples = new ArrayList<>();
        for (int r = 0; r < ROUNDS; r++) {
            var write = new HollowWriteStateEngine();
            var mapper = new HollowObjectMapper(write);
            var together = new CyclicBarrier(THREADS);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                int me = t;
                fs.add(pool.submit(() -> {
                    together.await();
                    mapper.add(new Data.Movie(me, r0()));
                    return null;
                }));
            }
            try {
                for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
                var out = new ByteArrayOutputStream();
                write.prepareForWrite();
                new HollowBlobWriter(write).writeSnapshot(out);
                var read = new HollowReadStateEngine();
                new HollowBlobReader(read).readSnapshot(HollowBlobInput.serial(out.toByteArray()));
                var index = new HollowPrimaryKeyIndex(read, "Movie", "id");
                for (int id = 0; id < THREADS; id++) {
                    int ordinal = index.getMatchingOrdinal(id);
                    String wrong = ordinal < 0 ? "id " + id + " missing" : Data.check((com.netflix.hollow.core.read.dataaccess.HollowDataAccess) read, ordinal, id);
                    if (wrong != null) {
                        bad++;
                        if (examples.size() < 3) examples.add("round " + r + ": " + wrong);
                        break;
                    }
                }
            } catch (Exception e) {
                bad++;
                if (examples.size() < 3) examples.add("round " + r + ": " + e);
            }
        }
        System.out.println("RESULT first use of a mapper: rounds=" + ROUNDS + " wrong=" + bad + " " + examples);
        System.exit(0);
    }

    static long r0() {
        return 0;
    }
}
