---
paths: ["**/RunOutcomes.java"]
---

<!-- VIBETAGS-START -->
# Rules for RunOutcomes

## Thread-Safety Guarantee
- **Strategy**: LOCK_FREE
- **Note**: Counts are LongAdders and values sit in a ConcurrentHashMap merge, each call's callbacks in its own ConcurrentLinkedQueue, each subject's states in arrival order in one too, each cancel's time set once with putIfAbsent, each submitted id's counts in LongAdders and each effect's acknowledgements in a ConcurrentLinkedQueue, so concurrent recorders never lose an update; the assertions read totals after the run, when no worker is still recording.
<!-- VIBETAGS-END -->
