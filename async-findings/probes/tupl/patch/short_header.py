"""Candidate fix for Tupl 1.9.1: do not write a fragmented value over a plain value that has a one byte header.

usage: python -I short_header.py <Node.java of tupl 1.9.1> <outdir>

In Node.updateLeafValue, a new value of exactly the old length is copied in place and the fragmented bit is OR-ed into
the old value header. A header of one byte (plain value of 1 to 127 bytes) has no room for that bit: 0x40 is part of
the length there. A fragmented value then reads as a plain value, 64 bytes longer when the old length was 64 or less.
With the change such an update takes the path that allocates a new entry.
"""
import pathlib
import sys

source, outdir = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
outdir.mkdir(parents=True, exist_ok=True)
text = source.read_text(encoding="utf-8")

start = text.index("    void updateLeafValue(BTree tree, int pos, int vfrag, byte[] value)")
end = text.index("            if (valueLen == len) {", start)
method = text[start:end]

old = "            if (valueLen > len) {\n"
assert method.count(old) == 1
method = method.replace(old, "            if (valueLen > len || (vfrag != 0 && valueLen == len && p_byteGet(pageAddr, valueHeaderLoc) >= 0)) {\n")

(outdir / "Node.java").write_text(text[:start] + method + text[end:], encoding="utf-8")
print("patched Node.java")
