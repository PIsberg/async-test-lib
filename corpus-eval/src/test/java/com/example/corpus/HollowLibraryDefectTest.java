package com.example.corpus;

// caught-by #1928: INVARIANT ids the set holds after 30 deltas

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.consumer.fs.HollowFilesystemBlobRetriever;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.api.producer.fs.HollowFilesystemPublisher;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import com.netflix.hollow.core.index.HollowSparseIntegerSet;
import com.netflix.hollow.core.write.objectmapper.HollowPrimaryKey;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Netflix Hollow 7.17.0: a {@code HollowSparseIntegerSet} that listens for delta updates loses
 * the value of every record a delta modifies, until it is empty. A modified record reaches the
 * listener as a removed ordinal and an added one with the same value, and {@code endUpdate} sets
 * the added values before it clears the removed ones (async-findings report 86, #1928; upstream
 * Netflix/hollow#873, open).
 *
 * <p>No detector names it, and it needs no race: the run is the setting the report used, one
 * worker of each round publishing and applying a delta while the others read. After the run the
 * set must still hold every id, none of which was ever removed. The twin asks a
 * {@code HollowPrimaryKeyIndex} following the same deltas, which keeps every id.
 */
class HollowLibraryDefectTest {

    /** Hollow logs every cycle at INFO; kept here so the level is not lost to garbage collection. */
    private static final Logger HOLLOW_LOG = Logger.getLogger("com.netflix.hollow");

    static {
        HOLLOW_LOG.setLevel(Level.WARNING);
    }

    private static final int IDS = 500;
    private static final int THREADS = 6;

    @HollowPrimaryKey(fields = "id")
    public static class Movie {
        int id;
        long version;

        Movie(int id, long version) {
            this.id = id;
            this.version = version;
        }
    }

    /** A producer and a consumer; every cycle modifies a tenth of the records and removes none. */
    private static final class Feed {
        final Path dir;
        final HollowProducer producer;
        final HollowConsumer consumer;
        final long[] versions = new long[IDS];
        final Random random = new Random(3);
        int cycle;

        Feed(Path dir) {
            this.dir = dir;
            producer = HollowProducer.withPublisher(new HollowFilesystemPublisher(dir))
                    .withBlobStagingDir(dir.resolve("staging").toFile()).build();
            producer.initializeDataModel(Movie.class);
            consumer = HollowConsumer.withBlobRetriever(new HollowFilesystemBlobRetriever(dir)).build();
            advance();
        }

        synchronized void advance() {
            cycle++;
            for (int id = 0; id < IDS; id++) {
                if (cycle > 1 && random.nextInt(10) == 0) {
                    versions[id] = cycle;
                }
            }
            long[] now = versions.clone();
            consumer.triggerRefreshTo(producer.runCycle(state -> {
                for (int id = 0; id < IDS; id++) {
                    state.add(new Movie(id, now[id]));
                }
            }));
        }

        /** Deletes the blobs; a failure to delete is added to the test's own failure, never hides it. */
        static void delete(Path dir, Throwable failure) throws Throwable {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                if (failure == null) {
                    throw e;
                }
                failure.addSuppressed(e);
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** Runs the deltas beside readers of {@code contains}, then counts the ids it still holds. */
    private static int heldAfterDeltas(Feed feed, IntPredicate contains) throws Throwable {
        AtomicInteger slots = new AtomicInteger();
        LibraryDefectRuns.run(config(THREADS, 30).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
            if (slots.getAndIncrement() % THREADS == 0) {
                feed.advance(); // one worker per round publishes and applies a delta
                return;
            }
            for (int i = 0; i < 50; i++) {
                contains.test(random.nextInt(IDS));
            }
        });
        return held(contains);
    }

    private static int held(IntPredicate contains) {
        int held = 0;
        for (int id = 0; id < IDS; id++) {
            if (contains.test(id)) {
                held++;
            }
        }
        return held;
    }

    @Test
    @Tag("async-finding-1928")
    void sparseSetLosesIdsThatWereNeverRemoved() throws Throwable {
        Path dir = Files.createTempDirectory("corpus-hollow");
        Throwable failure = null;
        try {
            Feed feed = new Feed(dir);
            HollowSparseIntegerSet set = new HollowSparseIntegerSet(feed.consumer.getStateEngine(), "Movie", "id");
            set.listenForDeltaUpdates();
            assertEquals(IDS, held(set::get), "before any delta the set holds every id");
            int held = heldAfterDeltas(feed, set::get);
            assertTrue(held < IDS, "the sparse set still holds all " + IDS + " ids after the deltas");
        } catch (Throwable t) {
            failure = t;
        }
        Feed.delete(dir, failure);
    }

    @Test
    void primaryKeyIndexKeepsEveryId() throws Throwable {
        Path dir = Files.createTempDirectory("corpus-hollow");
        Throwable failure = null;
        try {
            Feed feed = new Feed(dir);
            HollowPrimaryKeyIndex index = new HollowPrimaryKeyIndex(feed.consumer.getStateEngine(), "Movie", "id");
            index.listenForDeltaUpdates();
            assertEquals(IDS, heldAfterDeltas(feed, id -> index.getMatchingOrdinal(id) >= 0));
        } catch (Throwable t) {
            failure = t;
        }
        Feed.delete(dir, failure);
    }
}
