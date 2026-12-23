#!/usr/bin/env python3
"""Candidate fix for Ebean 19.6.0: findId puts the bean it loaded into the bean cache with beanCachePutDirect,
which overwrites without comparing versions, while a commit's cacheBeanUpdate does nothing when there is no
entry yet. A load that started before a commit and stores after it leaves the old row cached. With this change
each bean cache counts the commits that updated it; findId notes the count before it queries and puts the bean
only if no commit updated that cache meanwhile.

Usage: python -I skip-stale-cache-put.py <ebean-core 19.6.0 sources dir> <out dir>"""
import pathlib, sys

def once(text, old, new):
    assert text.count(old) == 1, old
    return text.replace(old, new)

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
base = "io/ebeaninternal/server/"
files = {}
h = (src / (base + "deploy/BeanDescriptorCacheHelp.java")).read_text(encoding="utf-8")
h = once(h, "  void cacheBeanUpdate(String key, Map<String, Object> changes, boolean updateNaturalKey, long version) {\n",
  "  private static final java.util.concurrent.ConcurrentMap<String, java.util.concurrent.atomic.AtomicLong> UPDATES = new java.util.concurrent.ConcurrentHashMap<>();\n\n"
  "  private java.util.concurrent.atomic.AtomicLong updates() {\n    return UPDATES.computeIfAbsent(cacheName, k -> new java.util.concurrent.atomic.AtomicLong());\n  }\n\n"
  "  long beanCacheUpdates() {\n    return updates().get();\n  }\n\n"
  "  void beanCachePutIfNotUpdatedSince(EntityBean bean, long updatesBefore) {\n    java.util.concurrent.atomic.AtomicLong updates = updates();\n    synchronized (updates) {\n      if (updates.get() == updatesBefore) {\n        beanCachePut(bean);\n      }\n    }\n  }\n\n"
  "  void cacheBeanUpdate(String key, Map<String, Object> changes, boolean updateNaturalKey, long version) {\n    java.util.concurrent.atomic.AtomicLong updates = updates();\n    synchronized (updates) {\n      updates.incrementAndGet();\n      cacheBeanUpdateUnderLock(key, changes, updateNaturalKey, version);\n    }\n  }\n\n"
  "  private void cacheBeanUpdateUnderLock(String key, Map<String, Object> changes, boolean updateNaturalKey, long version) {\n")
files["deploy/BeanDescriptorCacheHelp.java"] = h
d = (src / (base + "deploy/BeanDescriptor.java")).read_text(encoding="utf-8")
d = once(d, "  public void cacheBeanPut(EntityBean bean) {\n    cacheHelp.beanCachePut(bean);\n  }\n",
  "  public void cacheBeanPut(EntityBean bean) {\n    cacheHelp.beanCachePut(bean);\n  }\n\n"
  "  public long cacheBeanUpdates() {\n    return cacheHelp.beanCacheUpdates();\n  }\n\n"
  "  public void cacheBeanPutIfNotUpdatedSince(EntityBean bean, long updatesBefore) {\n    cacheHelp.beanCachePutIfNotUpdatedSince(bean, updatesBefore);\n  }\n")
files["deploy/BeanDescriptor.java"] = d
q = (src / (base + "query/DefaultOrmQueryEngine.java")).read_text(encoding="utf-8")
q = once(q, "    flushJdbcBatchOnQuery(request);\n    BeanFindController finder = request.finder();\n\n    T result;\n",
  "    flushJdbcBatchOnQuery(request);\n    BeanFindController finder = request.finder();\n    long cacheUpdatesBefore = request.descriptor().cacheBeanUpdates();\n\n    T result;\n")
q = once(q, "      request.descriptor().cacheBeanPut((EntityBean) result);\n    }\n    return result;\n  }\n\n}",
  "      request.descriptor().cacheBeanPutIfNotUpdatedSince((EntityBean) result, cacheUpdatesBefore);\n    }\n    return result;\n  }\n\n}")
files["query/DefaultOrmQueryEngine.java"] = q
for rel, text in files.items():
    p = out / rel.split("/")[-1]
    out.mkdir(parents=True, exist_ok=True)
    p.write_text(text, encoding="utf-8")
print("patched", ", ".join(files))
