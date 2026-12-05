"""Marks a local transaction rollback-only whenever the broker rejects a message posted in it.

usage: python -I rollbackonly.py <StandardReceivingLinkEndpoint.java of qpid-broker 10.1.1> <outdir>
"""
import pathlib
import sys

source, outdir = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = source.read_text(encoding="utf-8")
anchor = "                    Outcome sourceDefaultOutcome = getSource().getDefaultOutcome();"
assert text.count(anchor) == 1
fix = (
    "                    if (outcome instanceof Rejected && transaction instanceof LocalTransaction)\n"
    "                    {\n"
    "                        ((LocalTransaction) transaction).setRollbackOnly();\n"
    "                    }\n\n"
)
outdir.mkdir(parents=True, exist_ok=True)
(outdir / source.name).write_text(text.replace(anchor, fix + anchor), encoding="utf-8")
print("patched", outdir / source.name)
