# Apache MINA 2.2.10: concurrent `session.write` through `TextLineEncoder` silently drops messages; commons-pool 1.6 clean

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. mina-core 2.2.10 and commons-pool 1.6 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `mina/` and `commons-pool1/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once under the agent.

## MINA 2.2.10: confirmed defect, **medium**

**Verdict:** confirmed defect (**medium**: an ordinary operation, `IoSession.write` from several threads, loses messages with no error reaching the caller). `TextLineEncoder.encode` (`TextLineEncoder.java:149-154`) reads one `CharsetEncoder` from a session attribute, creates and stores it if absent, and then encodes with it:

```java
CharsetEncoder encoder = (CharsetEncoder) session.getAttribute(ENCODER);
if (encoder == null) { encoder = charset.newEncoder(); session.setAttribute(ENCODER, encoder); }
...
buf.putString(value, encoder);
```

`ProtocolCodecFilter` runs the encoder in the thread that calls `session.write`, so every writer thread of a session shares that one `CharsetEncoder`, which has mutable coding state and is not thread-safe. When two threads are inside it at once the JDK's state machine throws `IllegalStateException`, MINA wraps it in a `ProtocolEncoderException`, and that goes to the session's `exceptionCaught`. `session.write` itself returns normally, so the writer sees nothing, and the message never reaches the wire.

**How it was found.** `MinaSessionProbeTest` (one connected session, 6 threads x 100 = 600 writes over loopback) delivered all 600 lines once each and the session's `getWrittenMessages()` read 600, so the probe's own assertions passed. Two detectors still fired, both at VERDICT tier: **SharedCharsetCoderDetector** ("CharsetEncoder accessed from 6 threads ... not thread-safe") and NonAtomicConcurrentMapUpdateDetector (a get-then-put of `TextLineEncoder.encoder` on the session's attribute map). I followed the first into the source. So the detector named a real defect that the probe's invariant did not catch at 600 writes.

**Reproduction without the agent and without async-test-lib:** `probes/mina/plain/EncoderMain.java`, compiled with `javac` against mina-core and slf4j-api and run with plain `java`. One session, every line distinct and well formed (it includes non-ASCII characters), a server that counts what it receives against the set of lines written, and a client `exceptionCaught` that counts what MINA reports.

| threads x writes | run | written | received | garbled | duplicated | write threw | client exceptionCaught |
|---|---|---|---|---|---|---|---|
| 1 x 40000 | 1 | 40000 | 40000 | 0 | 0 | 0 | 0 |
| 1 x 40000 | 2 | 40000 | 40000 | 0 | 0 | 0 | 0 |
| 8 x 5000 | 1 | 40000 | 39992 | 0 | 0 | 0 | 8 |
| 8 x 5000 | 2 | 40000 | 39997 | 0 | 0 | 0 | 3 |
| 8 x 5000 | 3 | 40000 | 39993 | 0 | 0 | 0 | 7 |

Each lost message matches one `exceptionCaught`, and the first is `ProtocolEncoderException: java.lang.IllegalStateException: Current state = RESET, new state = CODING_END` in all three multi-thread runs. With one writer thread nothing is lost in 2 runs. The loss rate is 3 to 8 per 40000 (0.0075 to 0.02 percent), so it only shows at volume, which is why 600 writes passed.

**Not verified.** I did not test other MINA codec factories, did not check whether MINA documents `IoSession.write` as thread-safe, did not test a connector with an `ExecutorFilter` ahead of the codec (which would move encoding off the caller's thread), and did not build a patched copy. Directions: encode under a lock per session, or keep the encoder in a `ThreadLocal` / create one per call (`Charset.newEncoder()` is cheap), or document that a session must be written from one thread.

### Draft upstream issue (not filed)

> `TextLineEncoder` shares one `CharsetEncoder` per session, so concurrent `IoSession.write` calls lose messages. `TextLineEncoder.java:149-154` stores the encoder as a session attribute and uses it without synchronisation in the calling thread. 2.2.10, JDK 27, loopback, 8 threads x 5000 writes to one session: 3 to 8 of 40000 lines never arrive, each reported only to `exceptionCaught` as `ProtocolEncoderException: IllegalStateException: Current state = RESET, new state = CODING_END`; the caller of `write` sees no error. One writer thread loses none. Repro: `async-findings/probes/mina/plain/EncoderMain.java`.

## commons-pool 1.6 (`GenericObjectPool`, maxActive 4, blocking): clean

`Pool1ProbeTest`, 6 x 100 = 600 borrows: no object lent to two threads at once, at most 4 lent (max seen 4), nothing threw, `getNumActive()` back to 0 and 2 idle at the end (`maxIdle` is 2; 187 objects were made over the run, as the idle limit destroys returns). No detector output at all.

## What this says

- A second library defect in a row of iterations (34, 35) and the first with message loss. It was found by a VERDICT-tier detector, SharedCharsetCoderDetector, which was right.
- The detector fired on a run whose invariant held, and the symptom needed 40000 writes. That is the case for reading VERDICT reports even when the probe passes.
- Not probed: MINA's other codecs, UDP, and `ExecutorFilter` placement.

## Not verified

- Only JDK 27 and 2.2.10; three multi-thread plain runs and two single-thread runs.
- That the lost messages are exactly the `exceptionCaught` ones is read from the matching counts, not from correlating each message.
