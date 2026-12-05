"""Candidate fix for the second LmdbStore hang in RDF4J 6.1.0: do not leave the id-set write transaction open.

PersistentSet.remove() begins an LMDB write transaction and returns without committing it, so it can later be
committed by another thread. Commits it where filterUsedIdsInTripleStore() ends. Apply after
platform-ingest-thread.py, to the file that script wrote.
Usage: python set-transaction.py <output dir of platform-ingest-thread.py>
"""
import pathlib
import sys

path = pathlib.Path(sys.argv[1]) / "LmdbSailStore.java"
text = path.read_text(encoding="utf-8")
old = "tripleStore.filterUsedIds(unusedIds);\n\t\t\t}\n"
new = "tripleStore.filterUsedIds(unusedIds);\n\t\t\t}\n\t\t\tsetFactory.commit();\n"
assert text.count(old) == 1, "anchor not found exactly once"
path.write_text(text.replace(old, new), encoding="utf-8")
print(path)
