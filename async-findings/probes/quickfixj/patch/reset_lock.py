#!/usr/bin/env python3
"""Candidate fix: Session.resetState holds the outgoing sequence number lock while the store is reset.

usage: python -I reset_lock.py SRC/quickfix/Session.java OUTDIR
"""
import pathlib
import sys

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
text = src.read_text(encoding="utf-8")
old = """        try {
            state.reset();
            stateListener.onReset(sessionID);
        } finally {
"""
new = """        try {
            state.lockSenderMsgSeqNum(); // PROBE PATCH
            try {
                state.reset();
            } finally {
                state.unlockSenderMsgSeqNum();
            }
            stateListener.onReset(sessionID);
        } finally {
"""
if text.count(old) != 1:
    sys.exit("anchor found %d times" % text.count(old))
out.mkdir(parents=True, exist_ok=True)
(out / src.name).write_text(text.replace(old, new), encoding="utf-8")
print("patched", out / src.name)
