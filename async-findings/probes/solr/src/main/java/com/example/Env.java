package com.example;

import java.nio.file.*;
import java.util.stream.*;
import org.apache.solr.client.solrj.embedded.EmbeddedSolrServer;

/** Copies the bundled solr home to a temp dir and opens an embedded server on core c1. */
public final class Env {
  private Env() {}
  public static Path home() throws Exception {
    Path dst = Files.createTempDirectory("solrhome");
    String[] files = {"solr.xml", "c1/core.properties", "c1/conf/schema.xml", "c1/conf/solrconfig.xml"};
    for (String f : files) {
      Path d = dst.resolve(f);
      Files.createDirectories(d.getParent());
      try (var in = Env.class.getResourceAsStream("/solrhome/" + f)) { Files.copy(in, d); }
    }
    return dst;
  }
  public static EmbeddedSolrServer open(Path home) { return new EmbeddedSolrServer(home, "c1"); }
}
