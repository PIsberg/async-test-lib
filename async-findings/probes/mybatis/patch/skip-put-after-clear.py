#!/usr/bin/env python3
"""Candidate fix for MyBatis 3.6.0: TransactionalCache puts the rows a session read into the shared second-level
cache when that session commits, even when another session committed a write to the namespace (and so cleared
the cache) after the read. The old row then stays cached until the namespace is written again. With this change
each read remembers how many clears the cache had seen; on commit a row read before a later clear is not put.

Usage: python -I skip-put-after-clear.py <TransactionalCache.java of 3.6.0> <out dir>"""
import pathlib, sys

def once(text, old, new):
    assert text.count(old) == 1, old
    return text.replace(old, new)

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
t = src.read_text(encoding="utf-8")
t = once(t, "import java.util.Set;\n", "import java.util.Set;\nimport java.util.concurrent.ConcurrentHashMap;\nimport java.util.concurrent.ConcurrentMap;\nimport java.util.concurrent.atomic.AtomicLong;\n")
t = once(t, "  private final Set<Object> entriesMissedInCache;\n",
  "  private final Set<Object> entriesMissedInCache;\n"
  "  // clears of each shared cache, and for each key this session read, the count when it was read\n"
  "  private static final ConcurrentMap<Cache, AtomicLong> CLEARS = new ConcurrentHashMap<>();\n"
  "  private final Map<Object, Long> readAt = new HashMap<>();\n\n"
  "  private AtomicLong clears() {\n    return CLEARS.computeIfAbsent(delegate, k -> new AtomicLong());\n  }\n")
t = once(t, "    Object object = delegate.getObject(key);\n    if (object == null) {\n      entriesMissedInCache.add(key);\n",
  "    readAt.putIfAbsent(key, clears().get());\n    Object object = delegate.getObject(key);\n    if (object == null) {\n      entriesMissedInCache.add(key);\n")
t = once(t, "  public void putObject(Object key, Object object) {\n    entriesToAddOnCommit.put(key, object);\n",
  "  public void putObject(Object key, Object object) {\n    readAt.putIfAbsent(key, clears().get());\n    entriesToAddOnCommit.put(key, object);\n")
t = once(t, "  public void commit() {\n    if (clearOnCommit) {\n      delegate.clear();\n    }\n    flushPendingEntries();\n    reset();\n",
  "  public void commit() {\n    AtomicLong clears = clears();\n    synchronized (clears) {\n      if (clearOnCommit) {\n        delegate.clear();\n        clears.incrementAndGet();\n      }\n      flushPendingEntries(clears.get());\n    }\n    reset();\n")
t = once(t, "  private void flushPendingEntries() {\n    for (Map.Entry<Object, Object> entry : entriesToAddOnCommit.entrySet()) {\n      delegate.putObject(entry.getKey(), entry.getValue());\n    }\n    for (Object entry : entriesMissedInCache) {\n      if (!entriesToAddOnCommit.containsKey(entry)) {\n",
  "  private boolean readBeforeAClear(Object key, long clearsNow) {\n    Long at = readAt.get(key);\n    return at != null && at != clearsNow;\n  }\n\n"
  "  private void flushPendingEntries(long clearsNow) {\n    for (Map.Entry<Object, Object> entry : entriesToAddOnCommit.entrySet()) {\n      if (!readBeforeAClear(entry.getKey(), clearsNow)) {\n        delegate.putObject(entry.getKey(), entry.getValue());\n      }\n    }\n    for (Object entry : entriesMissedInCache) {\n      if (!entriesToAddOnCommit.containsKey(entry) && !readBeforeAClear(entry, clearsNow)) {\n")
t = once(t, "    entriesMissedInCache.clear();\n  }\n", "    entriesMissedInCache.clear();\n    readAt.clear();\n  }\n")
out.mkdir(parents=True, exist_ok=True)
(out / "TransactionalCache.java").write_text(t, encoding="utf-8")
print("patched TransactionalCache.java")
