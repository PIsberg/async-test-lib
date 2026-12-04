#!/usr/bin/env python3
"""Candidate fix: fail a commit whose update finds its record gone.
Usage: refuse-update-of-deleted-record.py <OAbstractPaginatedStorage.java in> <out>"""
import re
import sys

source = open(sys.argv[1], encoding="utf-8").read()
anchor = re.compile(r"(\n            txEntry\.setResultData\(updateRes\.getResult\(\)\);)")
assert len(anchor.findall(source)) == 1
check = """
            if (updateRes.getResult() == -1) {
              throw new OConcurrentModificationException(
                  rid, -1, rec.getVersion(), ORecordOperation.UPDATED);
            }"""
source = anchor.sub(lambda m: check + m.group(1), source)
open(sys.argv[2], "w", encoding="utf-8", newline="\n").write(source)
