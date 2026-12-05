package com.example;

import java.nio.file.Files;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.janusgraph.core.Cardinality;
import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphFactory;
import org.janusgraph.core.Multiplicity;
import org.janusgraph.core.PropertyKey;
import org.janusgraph.core.EdgeLabel;
import org.janusgraph.core.schema.ConsistencyModifier;
import org.janusgraph.core.schema.JanusGraphIndex;
import org.janusgraph.core.schema.JanusGraphManagement;

/**
 * An embedded JanusGraph with the schema the documentation gives for uniqueness: a unique composite index and
 * ONE2ONE / SINGLE constraints, all with ConsistencyModifier.LOCK. Backends: berkeleyje, inmemory.
 */
public final class Graphs {
    public static JanusGraph open(String backend) throws Exception {
        JanusGraphFactory.Builder b = JanusGraphFactory.build().set("storage.backend", backend);
        if (backend.equals("berkeleyje")) {
            String dir = System.getProperty("janus.dir");
            b.set("storage.directory", dir != null ? dir : Files.createTempDirectory("janus").toString());
        }
        for (String p : System.getProperty("janus", "").split(",")) {
            if (!p.isEmpty()) {
                String[] kv = p.split("=", 2);
                b.set(kv[0], kv[1].matches("true|false") ? (Object) Boolean.valueOf(kv[1]) : kv[1].matches("\\d+") ? (Object) Integer.valueOf(kv[1]) : kv[1]);
            }
        }
        JanusGraph g = b.open();
        JanusGraphManagement m = g.openManagement();
        PropertyKey name = m.makePropertyKey("name").dataType(String.class).cardinality(Cardinality.SINGLE).make();
        JanusGraphIndex byName = m.buildIndex("byName", Vertex.class).addKey(name).unique().buildCompositeIndex();
        m.setConsistency(byName, ConsistencyModifier.LOCK);
        PropertyKey value = m.makePropertyKey("value").dataType(Integer.class).cardinality(Cardinality.SINGLE).make();
        m.setConsistency(value, ConsistencyModifier.LOCK);
        PropertyKey tag = m.makePropertyKey("tag").dataType(String.class).cardinality(Cardinality.SINGLE).make();
        m.buildIndex("byTag", Vertex.class).addKey(tag).buildCompositeIndex();
        EdgeLabel spouse = m.makeEdgeLabel("spouse").multiplicity(Multiplicity.ONE2ONE).make();
        m.setConsistency(spouse, ConsistencyModifier.LOCK);
        m.makeEdgeLabel("knows").multiplicity(Multiplicity.MULTI).make();
        m.commit();
        return g;
    }
}
