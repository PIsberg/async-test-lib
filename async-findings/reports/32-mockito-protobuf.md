# Mockito 5.25.0 and protobuf-java 4.36.2: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Both are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `mockito/` and `protobuf/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked for hard invariants. Mockito records every call on a shared mock, and a lost record shows as a wrong `verify(times(n))`. Protobuf messages are immutable but memoise their size and hash lazily on first use.

## Mockito 5.25.0: clean

`MockitoSharedMockProbeTest`: one mock of a three-method interface, stubbed with `thenAnswer` and `thenReturn` before the threads start, then called from 6 threads x 100 = 600 bodies. Every answer was right, nothing threw, and afterwards `verify(times(600))` held for `twice(anyInt())`, for `name()` and for `ping(captor)`. The captor held 600 values, all distinct. Passed.

Detector output: AtomicityValidator (PROMPT) on `InvocationContainerImpl.invocationForStubbing`, "mixed read/write compound access across 6 threads". That field is overwritten by every call so that a following `when(...)` can attach to it. Mockito's documentation says stubbing a mock while other threads use it is unsupported, and this probe does not stub during the run, so the field's value is never read back. I read this as the documented design and did not build a control: not verified.

## protobuf-java 4.36.2: clean

`ProtobufSharedMessageProbeTest`: a 40-entry `Struct` re-parsed from bytes so it carries no memoised size or hash, then 6 threads x 100 = 600 bodies each calling `getSerializedSize()`, `hashCode()`, `toByteString()` and a parse-and-`equals` round trip against reference values computed on another instance first. Every value matched and nothing threw. Passed. No detector output at all. The run took 43.9 s under the agent for 600 small bodies; I did not time it without the agent, so I make no claim about the cost.

## What this says

No library defect, no new false-positive class, and no VERDICT-tier report. Silence on protobuf is evidence only for what ran: generated messages with a builder, `JsonFormat` and `DynamicMessage` were not probed, and a `Struct` is a small slice of the runtime.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The Mockito field report was read against its documented limitation, not reproduced.
