package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.consumer.fs.HollowFilesystemBlobRetriever;
import com.netflix.hollow.api.objects.generic.GenericHollowObject;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.api.producer.fs.HollowFilesystemPublisher;
import com.netflix.hollow.core.write.objectmapper.HollowPrimaryKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** The model and the plumbing: a filesystem blob store, a producer and a consumer, all with default settings. */
public final class Data {
    @HollowPrimaryKey(fields = "id")
    public static class Movie {
        int id;
        String title;
        long version;
        List<String> cast;
        Set<Integer> tags;
        Map<String, String> attrs;

        public Movie(int id, long version) {
            this.id = id;
            this.version = version;
            this.title = "title-" + id + "-" + version;
            this.cast = new ArrayList<>(List.of("a" + id, "b" + (id % 7), "c" + version));
            this.tags = new HashSet<>(List.of(id, id + 1, (int) version + 2));
            this.attrs = new HashMap<>(Map.of("k" + (id % 5), "v" + id + "-" + version, "shared", "s"));
        }
    }

    public static Path dir() throws Exception {
        return Files.createTempDirectory("hollow");
    }

    public static HollowProducer producer(Path dir) {
        HollowProducer.Builder<?> b = HollowProducer.withPublisher(new HollowFilesystemPublisher(dir));
        if (Boolean.getBoolean("reshard")) b.withTypeResharding(true).withTargetMaxTypeShardSize(Long.getLong("shardSize", 4096));
        if (Boolean.getBoolean("partitioned")) b.withPartitionedOrdinalMap(true);
        if (Boolean.getBoolean("holeFill")) b.withFocusHoleFillInFewestShards(true);
        HollowProducer p = b.build();
        p.initializeDataModel(Movie.class);
        return p;
    }

    public static HollowProducer.Incremental incremental(Path dir) {
        HollowProducer.Builder<?> b = HollowProducer.withPublisher(new HollowFilesystemPublisher(dir));
        if (Boolean.getBoolean("reshard")) b.withTypeResharding(true).withTargetMaxTypeShardSize(Long.getLong("shardSize", 4096));
        if (Boolean.getBoolean("partitioned")) b.withPartitionedOrdinalMap(true);
        if (Boolean.getBoolean("holeFill")) b.withFocusHoleFillInFewestShards(true);
        HollowProducer.Incremental p = b.buildIncremental();
        p.initializeDataModel(Movie.class);
        return p;
    }

    public static HollowConsumer consumer(Path dir) {
        return HollowConsumer.withBlobRetriever(new HollowFilesystemBlobRetriever(dir)).build();
    }

    /** @return null when the record at this ordinal is wholly the movie {id, some version}, else what is wrong */
    public static String check(HollowConsumer c, int ordinal, int id) {
        return check((com.netflix.hollow.core.read.dataaccess.HollowDataAccess) c.getStateEngine(), ordinal, id);
    }

    public static String check(com.netflix.hollow.core.read.dataaccess.HollowDataAccess access, int ordinal, int id) {
        GenericHollowObject m = new GenericHollowObject(access, "Movie", ordinal);
        int gotId = m.getInt("id");
        if (gotId != id) return "asked for " + id + " got " + gotId;
        long v = m.getLong("version");
        String title = m.getObject("title").getString("value");
        if (!title.equals("title-" + id + "-" + v)) return "id " + id + " version " + v + " title " + title;
        List<String> cast = new ArrayList<>();
        for (var e : m.getList("cast").objects()) cast.add(((GenericHollowObject) e).getString("value"));
        if (!cast.equals(List.of("a" + id, "b" + (id % 7), "c" + v))) return "id " + id + " version " + v + " cast " + cast;
        Set<Integer> tags = new HashSet<>();
        for (var e : m.getSet("tags").objects()) tags.add(((GenericHollowObject) e).getInt("value"));
        if (!tags.equals(new HashSet<>(List.of(id, id + 1, (int) v + 2)))) return "id " + id + " version " + v + " tags " + tags;
        Map<String, String> attrs = new HashMap<>();
        for (var e : m.getMap("attrs").entrySet()) {
            attrs.put(((GenericHollowObject) e.getKey()).getString("value"), ((GenericHollowObject) e.getValue()).getString("value"));
        }
        if (!attrs.equals(Map.of("k" + (id % 5), "v" + id + "-" + v, "shared", "s"))) return "id " + id + " version " + v + " attrs " + attrs;
        return null;
    }
}
