"""Candidate fix for Tupl 1.9.1: hold the commit lock, shared, from the rollback record to the end of the undo.

usage: python -I rollback_lock.py <LocalTransaction.java of tupl 1.9.1> <outdir>

Without it a checkpoint can fall between redoRollbackFinal and the end of undo.rollback(): the new redo log starts
after the rollback record, while the checkpoint still stores the undo log of the transaction as unfinished.
"""
import pathlib
import sys

source, outdir = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
outdir.mkdir(parents=True, exist_ok=True)
text = source.read_text(encoding="utf-8")

start = text.index("    private void doRollbackAll(int hasState) throws IOException {")
end = text.index("     * Rollback of a prepared transaction requires consensus.")
method = text[start:end]

old = "            if ((hasState & (HAS_SCOPE | HAS_COMMIT)) != 0) {\n"
assert method.count(old) == 1
method = method.replace(old, """            // released below, once the undo log is no longer registered
            held = mDatabase.commitLock().acquireShared();

""" + old)
method = method.replace("""        if (hasState != 0) {\n""", """        CommitLock.Shared held = null;
        try {
        if (hasState != 0) {\n""", 1)

old = """        mTxnId = 0;
    }
"""
assert method.count(old) == 1
method = method.replace(old, """        mTxnId = 0;
        } finally {
            if (held != null) {
                held.release();
            }
        }
    }
""")

(outdir / "LocalTransaction.java").write_text(text[:start] + method + text[end:], encoding="utf-8")
print("patched LocalTransaction.java")
