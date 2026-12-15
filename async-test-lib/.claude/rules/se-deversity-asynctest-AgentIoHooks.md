---
paths: ["**/AgentIoHooks.java"]
---

<!-- VIBETAGS-START -->
# Rules for AgentIoHooks

## Contract-Frozen Signature
- **Constraint**: You may change internal logic, but MUST NOT modify the method name, parameters, return type, or checked exceptions.
- **Reason**: Called from bytecode the agent rewrites: the method names and erased signatures here are matched by CollectionAccessWeaver.IO_ENTRIES and cannot change independently of it, and each hook returns exactly what the call it replaces returns. Every hook records before it makes the call, because the finding is that the lock was held while the thread blocked, which a call that blocks forever or throws still did, and then makes the original call with the same arguments and propagates its exceptions unchanged. The HeldLocks.anyHeld() check comes first so a call outside any lock costs one field read and allocates nothing: InputStream.read is among the hottest calls in user code. A stream is recorded only when it is a file or socket stream itself (realIo), because the weaver sees the static type and a ByteArrayInputStream or a buffering wrapper typed InputStream reaches the same hook; a numeric InetAddress is parsed, not resolved, and records nothing. DriverManager.getConnection must never be woven here: it is caller-sensitive and would search for drivers through this class's loader. The FileChannel and AsynchronousFileChannel lock hooks (#2188) feed NioFileLockConcurrencyDetector instead and are not guarded by HeldLocks, because an unserialized file lock is the finding whether or not a JVM lock is held: they record the attempt with its range before the call and the returned lock after it, and the file comes from FileChannelPaths, so a channel whose file cannot be read records nothing. The Selector, SelectableChannel.register and SelectionKey.interestOps hooks (#2189) feed NioSelectorConcurrencyDetector, also without the HeldLocks gate since the detector confirms the locks itself: a select or a key-set read is recorded before the call, and an open, a register, an interest change or a wakeup after it, because each of those is only true once the call returned.
<!-- VIBETAGS-END -->
