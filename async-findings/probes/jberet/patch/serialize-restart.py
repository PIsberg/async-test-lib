#!/usr/bin/env python3
"""Candidate fix for JBeret 3.2.0.Final, within one JVM: restartFailedOrStopped checks that the execution is the
most recent of its job instance and then creates a new execution, with nothing spanning the check and the
insert, so concurrent restarts of one failed execution all start. With this change the check and the start run
under one lock, so the second caller finds a newer execution and gets JobExecutionNotMostRecentException.
Restarts from several JVMs on one job repository would still need the repository to refuse the second insert.

Usage: python -I serialize-restart.py <AbstractJobOperator.java of 3.2.0.Final> <out dir>"""
import pathlib, sys

def once(text, old, new):
    assert text.count(old) == 1, old
    return text.replace(old, new)

src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
t = src.read_text(encoding="utf-8")
sig = "    private long restartFailedOrStopped(final long executionId, final JobExecutionImpl originalToRestart, final Properties restartParameters, final String user)\n            throws JobExecutionNotMostRecentException, JobRestartException {\n"
t = once(t, sig,
  "    private static final Object RESTART_LOCK = new Object();\n\n" + sig +
  "        synchronized (RESTART_LOCK) {\n            return restartFailedOrStoppedUnderLock(executionId, originalToRestart, restartParameters, user);\n        }\n    }\n\n" +
  sig.replace("restartFailedOrStopped(", "restartFailedOrStoppedUnderLock("))
out.mkdir(parents=True, exist_ok=True)
(out / "AbstractJobOperator.java").write_text(t, encoding="utf-8")
print("patched AbstractJobOperator.java")
