package com.example;

import java.nio.file.*;
import java.util.concurrent.*;
import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.tinkerpop.gremlin.structure.T;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerTransactionGraph;

/** The steps of Dangling on a graph with a graphLocation: close it (which saves it) and open it again. */
public final class Saved {
    public static void main(String[] args) throws Exception {
        var other = Executors.newSingleThreadExecutor();
        for (String format : new String[] {"gryo", "graphson", "graphml"}) {
          for (boolean removeB : new boolean[] {false, true}) {
            Path file = Files.createTempDirectory("tinker").resolve("graph." + format);
            var config = new BaseConfiguration();
            config.setProperty("gremlin.tinkergraph.graphLocation", file.toString());
            config.setProperty("gremlin.tinkergraph.graphFormat", format);
            // GraphML does not keep the type of an id, so name it
            config.setProperty("gremlin.tinkergraph.vertexIdManager", "INTEGER");
            config.setProperty("gremlin.tinkergraph.edgeIdManager", "INTEGER");
            // a first session that saves a good file
            var first = TinkerTransactionGraph.open(config);
            for (int i = 1; i <= 100; i++) first.addVertex(T.id, i, "name", "v" + i);
            first.tx().commit();
            try {
                first.close();
            } catch (Exception e) {
                System.out.println("RESULT " + format + ": the first close() threw " + e.getMessage().replaceAll(" at .*graph\\.\\w+", ""));
                continue;
            }
            long saved = Files.size(file);
            // a second session on that file
            var g = TinkerTransactionGraph.open(config);
            Vertex a = g.vertices(1).next();
            Vertex b = g.vertices(2).next();
            other.submit(() -> {
                if (removeB) g.vertices(2).next().remove();
                g.tx().commit();
                return null;
            }).get(10, TimeUnit.SECONDS);
            a.addEdge("knows", b, T.id, 1000);
            g.tx().commit();
            String closed = "returned";
            try {
                g.close();
            } catch (Exception e) {
                closed = "threw " + e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            String reopened;
            try {
                var again = TinkerTransactionGraph.open(config);
                reopened = "vertices " + again.getVerticesCount() + " of " + (removeB ? 99 : 100) + ", edges " + again.getEdgesCount();
            } catch (Exception e) {
                Throwable root = e;
                while (root.getCause() != null) root = root.getCause();
                reopened = "threw " + e.getClass().getSimpleName() + " (root " + root.getClass().getSimpleName() + ": " + root.getMessage() + ")";
            }
            System.out.println("RESULT " + format + (removeB ? ", vertex 2 removed under the edge" : ", control: nothing removed") + ": close() " + closed.replaceAll(" at .*graph\\.\\w+", "") + "; file " + saved + " bytes before, " + (Files.exists(file) ? Files.size(file) + " after" : "absent after") + "; open again: " + reopened);
          }
        }
        System.exit(0);
    }
}
