#!/usr/bin/env python3
"""The change of Netflix/hollow pull request 873 applied to HollowSparseIntegerSet.java of v7.17.0.
Usage: python -I pr873.py <HollowSparseIntegerSet.java> <outdir>"""
import pathlib
import sys

source = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
anchor = "        // when applying delta, check for duplicates, increment counts if duplicate values are found else set them\n"
assert source.count(anchor) == 1
source = source.replace(anchor, "        valuesToClear.removeAll(valuesToSet);\n\n" + anchor)
out = pathlib.Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
(out / "HollowSparseIntegerSet.java").write_text(source, encoding="utf-8")
