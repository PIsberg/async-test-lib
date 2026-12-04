#!/usr/bin/env python3
"""Candidate fix: RocksRawKVStore evaluates the operations of a conditional batch one after another.
Usage: apply-batches-one-at-a-time.py <RocksRawKVStore.java in> <out>"""
import sys

source = open(sys.argv[1], encoding="utf-8").read()
for batch, single, args in (
        ("batchCompareAndPut", "compareAndPut", "op.getKey(), op.getExpect(), op.getValue()"),
        ("batchPutIfAbsent", "putIfAbsent", "op.getKey(), op.getValue()"),
        ("batchGetAndPut", "getAndPut", "op.getKey(), op.getValue()")):
    head = "    public void %s(final KVStateOutputList kvStates) {\n" % batch
    assert source.count(head) == 1, batch
    body = ("        for (final KVState one : kvStates) {\n"
            "            final KVOperation op = one.getOp();\n"
            "            %s(%s, one.getDone());\n"
            "        }\n"
            "    }\n") % (single, args)
    start = source.index(head)
    end = source.index("\n    }\n", start) + len("\n    }\n")
    source = source[:start] + head + body + source[end:]
open(sys.argv[2], "w", encoding="utf-8", newline="\n").write(source)
