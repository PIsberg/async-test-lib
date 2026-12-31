#!/usr/bin/env bash
# run-watched.sh QUIET_SECONDS DUMP_FILE COMMAND [ARG...]
#
# Runs COMMAND and exits with its code. When it prints nothing for QUIET_SECONDS, dumps the threads
# of every JVM on the machine once, to DUMP_FILE and to stdout, and lets it run on: a test shard that
# stopped between two classes was killed by its step limit 57 minutes later with nothing in the log
# to say what it waited for (#2363).
#
# The file is written before the log, because a log nobody reads any more is one of the things that
# can stop a build: the copy to stdout would block with it, and the file still reaches the artifact.
set -uo pipefail

quiet=$1
dump=$2
shift 2

log="$(mktemp)"

dump_jvms() {
  echo "=== run-watched: nothing printed for ${1}s; dumping every JVM ($(date -u +%H:%M:%S) UTC) ==="
  for pid in $(jps -q 2>/dev/null | tr -d '\r'); do
    echo "########## jstack -l $pid ##########"
    # A JVM that is stuck at a safepoint does not answer, and must not take the others' dumps along.
    timeout 60 jstack -l "$pid" 2>&1 || echo "(jstack failed for $pid)"
    # jstack shows a carrier and not the virtual thread mounted on it, or any that is parked.
    echo "########## jcmd $pid Thread.dump_to_file ##########"
    if timeout 60 jcmd "$pid" Thread.dump_to_file -overwrite "$log.$pid" > /dev/null 2>&1; then
      cat "$log.$pid"
    else
      echo "(Thread.dump_to_file failed for $pid)"
    fi
    rm -f "$log.$pid"
  done
  echo "=== run-watched: dump complete ==="
}

watch() {
  # The sleep must not hold stdout: it outlives the kill below, and the step would wait for it.
  while sleep "$((quiet < 15 ? 1 : 15))" > /dev/null 2>&1; do
    silent=$(($(date +%s) - $(stat -c %Y "$log")))
    if [ "$silent" -ge "$quiet" ]; then
      mkdir -p "$(dirname "$dump")"
      dump_jvms "$silent" > "$dump"
      cat "$dump"
      return
    fi
  done
}

watch &
watcher=$!
# tee, so that the file's time says when the command last printed.
"$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}
kill "$watcher" 2> /dev/null
rm -f "$log"
exit "$status"