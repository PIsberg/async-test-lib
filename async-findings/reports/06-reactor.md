# Project Reactor 3.9.0: Sinks.many().multicast() under @AsyncTest

**Verdict:** clean. No invariant violated and no detector output.

## How @AsyncTest was used

Probe: `async-findings/probes/reactor/src/test/java/com/example/ReactorMulticastEmitProbeTest.java`.

- Sink: `Sinks.many().multicast().onBackpressureBuffer(1 << 16, false)`, with one subscriber that counts received items.
- Body: `emitted.incrementAndGet()`, then `sink.emitNext(n, busyLooping(5 s))`. The busy-looping handler retries when concurrent emission is refused.
- `@AfterEach`: complete the sink, dispose, and assert `emitted == received`.
- `@AsyncTest(threads = 6, invocations = 200, detectAll = true)`.

## Output

The test passed in 15.55 s. No detector printed anything.

## Fix

None needed.
