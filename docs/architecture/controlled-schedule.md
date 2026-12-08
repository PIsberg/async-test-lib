# The controlled schedule: what keeps a seed replayable

`controlledSchedule = true` runs a round's workers one at a time and decides who runs next from a
seed, so a seed that broke the object breaks it again on replay. That promise holds only under the
rules below. They used to live inline in the `@AICore` note on `ControlledSchedule`, which loaded
into every agent session; the note now keeps the core rule and points here. A change to
`ControlledSchedule` that touches one of these rules changes this page in the same commit.

- A seed replays a round only while every decision of who runs next depends on state changed at scheduling points: the statuses, priorities and step count that grant() and step() read, and the lock holds and pending acquisitions grant() consults (#1022), which change only at acquiring(), itself a point, and in acquired() and released(), which a worker calls in its own program order; an escaped worker's acquire or release lands outside a turn, but its round has already counted the escape.
- grant() must keep handing the round out when every ready worker waits on a held lock: the hold may be stale (a monitor released inside Object.wait is not seen), and withholding the round then stalls correct wait/notify code until the round times out (ControlledScheduleLockTest); each such grant is counted as a fallback.
- To keep holds from going stale, a woven Object.wait or Condition.await hands its holds back before waiting and takes them again after (releasingForWait, reacquiredAfterWait; lockOf finds a condition's ReentrantLock by asking it), and a worker re-confirms its own recorded holds with Thread.holdsLock or isHeldByCurrentThread at each of its points and at leave(), on its own thread, so the answer follows its program order and grant() still reads no thread state (#1048).
- Only watch() may read the clock or Thread.getState(), and it reads the state before asking whether the running worker, or an adopted child still arriving, is queued on the schedule's own lock, which is the scheduler's wait and never an escape (#1065, #1072); each decision it makes is counted as an escape, which is what tells the runner the seed no longer replays exactly, with one exception: an adopted child whose thread has terminated is marked done, not escaped (#1024), because while it ran to its end every peer was waiting, so the state the next grant reads is the same whenever watch() notices.
- Adopted children are ready from the moment they are adopted, so a grant never depends on how long the OS takes to start a thread; an adopted executor task (#1049) is ready from its woven submission the same way, joins at taskStarting on the pool thread and leaves at taskEnded, and one that has not started within STALL_NANOS is counted as an escape, since its executor may never run it.
- A worker waiting for an adopted task or child that escaped is let go and follows it out, free, to the real join or get: held for it, it could never be granted again, and the round hung (#1495); it is not a second escape, since the round already counted the one that ended the replay.
- A timed Future.get is a plain point, never a wait for the task, so it keeps its timeout (#1495).
- A worker whose wait for its turn an interrupt ends in the instant grant() picks it hands the turn back and gives back the hold the grant took for its pending acquire: watch() does not move a turn that was never acknowledged, so kept, it stalled its peers (#1495).
- A worker of a closed round is ignored and cleared wherever a thread's worker is read (current()), since an adopted thread never leaves: a pool thread reused in a later round otherwise took its stale worker for a round it was already in and ran that round's task uncontrolled with no escape counted (#1495).
- An adopted child joins at its first woven call, whichever it is, and that call then does its own work as it would for any worker: a join or a wait for a task waits inside the schedule, a start adopts the grandchild, and a lock the child already holds is recorded before it waits for its turn (#1495).
- A worker waiting at a rendezvous is OUTSIDE, not escaped (#1021), and once the last worker steps out no grant is made, by any path, until every one is back (returning), so the order a rendezvous releases workers in never decides who runs next; before that, a worker still waiting there holds up no grant, since its peers need turns to reach it (#1495).
- A grant() that read time or thread state, or an escape left uncounted, still passes every run and makes the printed replay line a false promise.

How to use it from a test is in
[configuration-options.md](../usage/configuration-options.md); the linearizability check's use of it
is in [linearizability-checking.md](../analysis/linearizability-checking.md).
