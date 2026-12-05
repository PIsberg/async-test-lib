#!/usr/bin/env python3
"""Candidate fix for the multi-threaded-transaction schema race: make the three getOrCreate* methods of
StandardJanusGraphTx synchronized. Usage: python -I sync-get-or-create.py <StandardJanusGraphTx.java of v1.2.0> <outdir>"""
import pathlib
import sys

source = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
for signature in (
    "public PropertyKey getOrCreatePropertyKey(String name, Object value, VertexProperty.Cardinality cardinality) {",
    "public PropertyKey getOrCreatePropertyKey(String name) {",
    "public EdgeLabel getOrCreateEdgeLabel(String name) {",
    "public VertexLabel getOrCreateVertexLabel(String name) {",
):
    assert source.count(signature) == 1, signature
    source = source.replace(signature, signature.replace("public ", "public synchronized ", 1))
out = pathlib.Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
(out / "StandardJanusGraphTx.java").write_text(source, encoding="utf-8")
