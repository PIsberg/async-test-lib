---
paths: ["**/AsyncTestAgent.java"]
---

<!-- VIBETAGS-START -->
# Rules for AsyncTestAgent

## Core Functionality
- **Sensitivity**: Critical
- **Note**: The INSTALLED gate must stay at-most-once per JVM: every entry point (premain, agentmain, selfAttach) races on one compareAndSet, and a second transformer would double-weave and double-count every access. Nothing may throw out of premain, since an exception there aborts JVM startup: install() catches Throwable and releases the gate. Both modes decorate the class file rather than rebase or redefine it (#1467, #715) and compile only the declared-method graph (#1985), and agentmain keeps RETRANSFORMATION + disableClassFormatChanges(), which is safe only while no weaver adds a member. Every weaver is stack-neutral and branch-free, so frames stay valid and only maxStack grows: COMPUTE_MAXS, never COMPUTE_FRAMES, which would load classes from inside the agent. ComputeWeaver alone adds an exception handler, and writes that handler's frame itself. SynchronizedMethodBlocks is no weaver but a transformer ahead of them: it clears a method's synchronized flag, which the JVM allows only as a class first loads, so it must clear it again on every retransformation of that class and never on one loaded before (#2113). Both modes use InitializationStrategy.NoOp, because Byte Buddy's self-injection made virtual threads pin on the Nexus lock (#984). A class whose loader cannot see the library is left unwoven (#1833), and module openings go only to the module of the library copy a loader resolves and fail silently (#659, #668, #855). The exact sequence each weaver inserts, the mode it runs in, and the module openings are in docs/agent/weaving.md; change that page with the weaver.
<!-- VIBETAGS-END -->
