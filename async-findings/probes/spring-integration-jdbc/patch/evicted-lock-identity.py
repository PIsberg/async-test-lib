#!/usr/bin/env python3
"""Candidate fix for Spring Integration JDBC 7.2.0: JdbcLock.doLock refuses an evicted lock only when the
registry has no entry for its key. Once the key has been obtained again there is an entry, so the evicted
object passes, and the two objects share one client id in the database. With this change doLock refuses a
lock object that is not the registry's current one for its key.

Usage: python -I evicted-lock-identity.py <JdbcLockRegistry.java of 7.2.0> <out dir>"""
import pathlib, sys

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = src.read_text(encoding="utf-8")
old = "if (!JdbcLockRegistry.this.locks.containsKey(this.key)) {"
assert text.count(old) == 1
text = text.replace(old, "if (JdbcLockRegistry.this.locks.get(this.key) != this) {")
out.mkdir(parents=True, exist_ok=True)
(out / "JdbcLockRegistry.java").write_text(text, encoding="utf-8")
print("patched JdbcLockRegistry.java")
