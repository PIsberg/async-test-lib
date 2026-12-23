#!/usr/bin/env python3
"""Candidate fix for Agroal 3.3: on return, ConnectionHandler.resetConnection restores auto-commit with
setAutoCommit(true), which JDBC defines to commit the open transaction, and with auto-commit configured
off it leaves the transaction open for the next borrower. With this change a connection that comes back
with auto-commit off is rolled back first, as HikariCP does.

Usage: python -I rollback-before-reset.py <ConnectionHandler.java of 3.3> <out dir>"""
import pathlib, sys

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = src.read_text(encoding="utf-8")
old = "        transactionActiveCheck = NO_ACTIVE_TRANSACTION;\n        if ( !dirtyAttributes.isEmpty() ) {\n"
assert text.count(old) == 1
text = text.replace(old,
    "        transactionActiveCheck = NO_ACTIVE_TRANSACTION;\n"
    "        if ( !connection.getAutoCommit() ) {\n"
    "            connection.rollback(); // never let an unfinished transaction be committed by the reset or by the next borrower\n"
    "        }\n"
    "        if ( !dirtyAttributes.isEmpty() ) {\n")
out.mkdir(parents=True, exist_ok=True)
(out / "ConnectionHandler.java").write_text(text, encoding="utf-8")
print("patched ConnectionHandler.java")
