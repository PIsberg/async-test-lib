#!/usr/bin/env python3
"""Candidate fix for JGit 7.8.1: FileReftableRefUpdate compares the expected value against a read taken
in tryLock(), which takes no lock, and addReftable() only checks that the table stack is current. Two
threads sharing one Repository can then both pass the comparison and both write. With this change
doUpdate() and doDelete() take the database lock, read the ref again and return LOCK_FAILURE when it
no longer has the value that was compared, before writing.

Usage: python -I recheck-under-lock.py <FileReftableDatabase.java of 7.8.1> <out dir>"""
import pathlib, sys

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = src.read_text(encoding="utf-8")

def once(old, new):
    global text
    assert text.count(old) == 1, old
    text = text.replace(old, new)

for writer in ("writeUpdate", "writeDelete"):
    once("\t\t\tif (!addReftable(this::%s)) {\n\t\t\t\treturn Result.LOCK_FAILURE;\n\t\t\t}\n" % writer,
         "\t\t\tReentrantLock recheck = getLock();\n"
         "\t\t\trecheck.lock();\n"
         "\t\t\ttry {\n"
         "\t\t\t\tif (!stillOld() || !addReftable(this::%s)) {\n"
         "\t\t\t\t\treturn Result.LOCK_FAILURE;\n"
         "\t\t\t\t}\n"
         "\t\t\t} finally {\n"
         "\t\t\t\trecheck.unlock();\n"
         "\t\t\t}\n" % writer)

once("\t\tvoid writeUpdate(ReftableWriter w) throws IOException {\n",
     "\t\t/** The ref still has the value tryLock() read and updateImpl() compared. Call under getLock(). */\n"
     "\t\tprivate boolean stillOld() throws IOException {\n"
     "\t\t\tRef now = exactRef(dstRef.getName());\n"
     "\t\t\tObjectId current = now == null || now.getObjectId() == null ? ObjectId.zeroId() : now.getObjectId();\n"
     "\t\t\tObjectId compared = getOldObjectId() == null ? ObjectId.zeroId() : getOldObjectId();\n"
     "\t\t\treturn AnyObjectId.isEqual(current, compared);\n"
     "\t\t}\n\n"
     "\t\tvoid writeUpdate(ReftableWriter w) throws IOException {\n")
if "import org.eclipse.jgit.lib.AnyObjectId;" not in text:
    once("import org.eclipse.jgit.lib.ObjectId;\n", "import org.eclipse.jgit.lib.AnyObjectId;\nimport org.eclipse.jgit.lib.ObjectId;\n")
out.mkdir(parents=True, exist_ok=True)
(out / "FileReftableDatabase.java").write_text(text, encoding="utf-8")
print("patched FileReftableDatabase.java")
