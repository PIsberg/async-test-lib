---
paths: ["**/AgentSleepHooks.java"]
---

<!-- VIBETAGS-START -->
# Rules for AgentSleepHooks

## Contract-Frozen Signature
- **Constraint**: You may change internal logic, but MUST NOT modify the method name, parameters, return type, or checked exceptions.
- **Reason**: Called from bytecode the agent rewrites, through the static substitution path: the method name and erased signature here are matched by ThreadSubstitutionTable.STATIC_ENTRIES and cannot change independently of it. The guard is the point - recording only when the thread's lockset holds a lock the detector can confirm is what separates the bug from rate limiting, back-off and polling, which are ordinary uses of Thread.sleep and vastly more common. Record before sleeping, not after: a sleep interrupted mid-way still held the lock for as long as it lasted, and the finding is about the holding rather than the completing. The hook must perform the original sleep and propagate InterruptedException unchanged. It must never call the single-argument recordSleep: that one resolves the held monitors through ThreadMXBean, which does not report virtual threads, so on the runner's default workers it answers none and the detector never fires. The plain forms must hand the detector the whole lockset (recordSleepUnderHeldLocks) rather than its top entry, which dropped a StampedLock on top and a confirmable lock below an unconfirmable one (#543). A sub-millisecond sleep must round up to one rather than truncate to zero: the detector drops anything at or below zero, so truncating turns a real lock-holding pause into the same silence an unwoven call site produces. The process-global writes (System.setProperty and clearProperty, Locale.setDefault, TimeZone.setDefault) are the same kind of static substitution: each records the write before performing it, so the lockset the detector probes is the one the write ran under, and returns what the JDK method returned.
<!-- VIBETAGS-END -->
