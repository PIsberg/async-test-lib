"""Candidate fix for the LmdbStore stall in RDF4J 6.1.0: run the ingest task on one platform thread.

Writes a patched LmdbSailStore.java taken from the 6.1.0 sources; compile it against the released jars and put
the classes in front of them. Usage: python platform-ingest-thread.py <rdf4j 6.1.0 checkout> <output dir>
"""
import pathlib
import sys

src = pathlib.Path(sys.argv[1]) / "core/sail/lmdb/src/main/java/org/eclipse/rdf4j/sail/lmdb/LmdbSailStore.java"
text = src.read_text(encoding="utf-8")
old = 'return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("LmdbTripleStore-Ingest-", 0).factory());'
new = 'return Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("LmdbTripleStore-Ingest-", 0).factory());'
assert text.count(old) == 1, "anchor not found exactly once"
out = pathlib.Path(sys.argv[2]) / src.name
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text(text.replace(old, new), encoding="utf-8")
print(out)
