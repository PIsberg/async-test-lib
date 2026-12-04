#!/usr/bin/env python3
"""Candidate fix: commit of a read-write transaction that Ignite already rolled back for exceeding its timeout fails.
Usage: fail-commit-after-timeout.py <ReadWriteTransactionImpl.java in> <out>"""
import sys

source = open(sys.argv[1], encoding="utf-8").read().replace("\r\n", "\n")
old = ("        if (finishFuture != null) {\n"
       "            return finishFuture;\n"
       "        }\n"
       "\n"
       "        return finishInternal(commit, executionTimestamp, full, true, timeoutExceeded);\n")
new = ("        if (finishFuture != null) {\n"
       "            if (commit && isRolledBackWithTimeoutExceeded()) {\n"
       "                return failedFuture(new TransactionException(\n"
       "                        org.apache.ignite.lang.ErrorGroups.Transactions.TX_ALREADY_FINISHED_WITH_TIMEOUT_ERR,\n"
       "                        format(\"Transaction was rolled back because it exceeded its timeout [id={}].\", id())));\n"
       "            }\n"
       "\n"
       "            return finishFuture;\n"
       "        }\n"
       "\n"
       "        return finishInternal(commit, executionTimestamp, full, true, timeoutExceeded);\n")
assert source.count(old) == 1
open(sys.argv[2], "w", encoding="utf-8", newline="\n").write(source.replace(old, new))
