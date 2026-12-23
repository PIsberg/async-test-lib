#!/usr/bin/env python3
"""Candidate fix for Vibur DBCP 26.0: a connection closed with a transaction open goes back to the pool as it is.
By default the next borrower inherits the transaction and its commit makes it permanent; with
resetDefaultsAfterUse the reset's setAutoCommit(true) commits it. With this change PoolOperations.restore rolls
back a connection that comes back with auto-commit off, before the close hooks run, as HikariCP does.

Usage: python -I rollback-on-close.py <PoolOperations.java of 26.0> <out dir>"""
import pathlib, sys

def once(text, old, new):
    assert text.count(old) == 1, old
    return text.replace(old, new)

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
t = src.read_text(encoding="utf-8")
t = once(t, "    public void restore(ConnHolder connHolder, boolean valid, SQLException[] exceptions) {\n",
  "    public void restore(ConnHolder connHolder, boolean valid, SQLException[] exceptions) {\n"
  "        if (valid) {\n"
  "            try {\n"
  "                var raw = connHolder.rawConnection();\n"
  "                if (!raw.getAutoCommit()) {\n"
  "                    raw.rollback(); // an unfinished transaction must not reach the next borrower or be committed by a reset\n"
  "                }\n"
  "            } catch (SQLException e) {\n"
  "                valid = false;\n"
  "            }\n"
  "        }\n")
out.mkdir(parents=True, exist_ok=True)
(out / "PoolOperations.java").write_text(t, encoding="utf-8")
print("patched PoolOperations.java")
