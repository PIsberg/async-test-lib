"""Candidate fixes for TinkerTransactionGraph 3.8.3.

usage: python -I fix.py <directory with the two sources of tinkergraph-gremlin 3.8.3> <outdir>

1. TinkerTransactionalIndex: adding to and removing from the set of one indexed value become atomic map operations.
2. TinkerTransactionGraph.addEdge: refused when touch() found that one of the vertices has been removed.
3. TinkerTransaction.doCommit: publishes edges before vertices, so that nobody reads a vertex that lists an edge
   which is not there yet.
"""
import pathlib
import sys

source, outdir = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
outdir.mkdir(parents=True, exist_ok=True)



# put() and removeContainer() of the index; addContainer() sits between them and is kept
index = (source / "TinkerTransactionalIndex.java").read_text(encoding="utf-8")
put_start = index.index("    private void put(final String key, final Object value, final TinkerElementContainer<T> container) {")
add_start = index.index("    private void addContainer(")
index = index[:put_start] + """    private void put(final String key, final Object value, final TinkerElementContainer<T> container) {
        index.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).compute(indexable(value), (v, objects) -> {
            final Set<TinkerElementContainer<T>> set = null == objects ? ConcurrentHashMap.newKeySet() : objects;
            set.add(container);
            return set;
        });
    }

""" + index[add_start:]
old = """                final Set<TinkerElementContainer<T>> objects = keyMap.get(indexableValue);
                if (null != objects) {
                    objects.remove(container);
                    if (objects.isEmpty())
                        keyMap.remove(indexableValue);
                }
"""
new = """                keyMap.computeIfPresent(indexableValue, (v, objects) -> {
                    objects.remove(container);
                    return objects.isEmpty() ? null : objects;
                });
"""
assert index.count(old) == 1
(outdir / "TinkerTransactionalIndex.java").write_text(index.replace(old, new), encoding="utf-8")
print("patched TinkerTransactionalIndex.java")

graph = (source / "TinkerTransactionGraph.java").read_text(encoding="utf-8")
old = """        addOutEdge(outVertex, label, edge);
        addInEdge(inVertex, label, edge);
"""
new = """        addOutEdge(outVertex, label, edge);
        addInEdge(inVertex, label, edge);
        if (outVertex.removed || inVertex.removed)
            throw new org.apache.tinkerpop.gremlin.structure.util.TransactionException(
                    "Conflict: a vertex of the new edge was removed in another transaction");
"""
assert graph.count(old) == 1
(outdir / "TinkerTransactionGraph.java").write_text(graph.replace(old, new), encoding="utf-8")
print("patched TinkerTransactionGraph.java")

tx = (source / "TinkerTransaction.java").read_text(encoding="utf-8")
vertices = "            changedVertices.forEach(v -> v.commit(txVersion));\n"
edges = "            changedEdges.forEach(e -> e.commit(txVersion));\n"
assert tx.count(vertices + edges) == 1
(outdir / "TinkerTransaction.java").write_text(tx.replace(vertices + edges, edges + vertices), encoding="utf-8")
print("patched TinkerTransaction.java")
