# LangChain4j 1.24.1: MessageWindowChatMemory.add() loses messages under concurrent use (MEDIUM)

Build: `dev.langchain4j:langchain4j` 1.24.1 (latest on Maven Central, lastUpdated 2026-11-26), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/langchain4j](../probes/langchain4j). Agent: `includes=com.example;dev.langchain4j`, alone and with `fields=true;collections=true`.

Picked for severity: an LLM application shares chat memory between request threads; a dropped message changes what the model is told.

## Result

Already reported upstream: langchain4j/langchain4j#7254 (open, filed 2026-11-24). Reproduced here independently.

| Probe | Setup | Result |
|---|---|---|
| `Shared` | `AiServices` assistant, one shared `MessageWindowChatMemory`, 1 thread x 200 calls | 400 messages (200 user), as expected |
| `Shared` | 16 threads x 200 calls | 2,258 messages (1,099 user) for 3,200 calls; 6,400 expected |
| `Shared` | 64 threads x 200 calls | 4,448 messages (2,245 user) for 12,800 calls; 25,600 expected |
| `Shared` with `-Dlock=true` (memory calls under `synchronized`) | 16 and 64 threads | 6,400 and 25,600 messages, none lost |
| `Services` | one memory per conversation id, 64 conversations x 300 turns | 19,200 of 19,200 replies as expected |
| `Memory` | shared window of 20 plus `InMemoryEmbeddingStore`, 32 threads x 2,000 | window never above 20, no null, store holds 64,000 of 64,000 |

No exception, log line or warning accompanies the loss. The adjacent-same-kind counts in the lock run are the interleaving of different callers, not a loss.

## Cause (read, then confirmed by the lock run)

`add` calls `messages()` (a copy from the store), appends, then `store.updateMessages(id, messages)` with the whole list: a read, copy and write-back with no lock, so two callers starting from one snapshot drop one message. Source: `MessageWindowChatMemory.add` in the 1.24.1 sources jar. No patch to the library was built; the wrapper lock above stands in for one.

## Upstream search

Issues search on the repository found #7254 (open) for this exact defect and #5250 (closed) for a related creation race. Not re-filed.

Reported upstream on 2026-12-07 as a comment on the open fix [langchain4j/langchain4j#7311](https://github.com/langchain4j/langchain4j/pull/7311#issuecomment-7486729943) (its locking turns `ConcurrentAddProbeTest` green on 1.24.1), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## What held

Per-conversation memories (`Services`) and `InMemoryEmbeddingStore` under mixed add and search.

## async-test-lib

`SharedMemoryTest`: 8 workers, 1,000 rounds, a fresh shared memory per round, two adds per worker; `detectAll = true`; no assertion.

| Agent | Reported |
|---|---|
| off | nothing |
| default | nothing |
| `fields=true;collections=true` | AtomicityValidator PROMPT on `SingleSlotChatMemoryStore.messages`: mixed read/write compound access across 8 threads, state changed between check/use windows |

Default mode misses it: issue [#1974](https://github.com/PIsberg/async-test-lib/issues/1974). The per-round loss count in that test is not reliable (the check ran after the last round only); the plain `Shared` numbers above are the evidence.

## Running it

```bash
cd async-findings/probes/langchain4j
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Shared
java -Dlock=true -cp "$CP" com.example.Shared
mvn -B test -Dtest=SharedMemoryTest             # add -Dprobe.agent= to run without the agent
```

## Not verified

- Streaming, tools and `addAsync` paths; persistent `ChatMemoryStore` implementations; `TokenWindowChatMemory`; Linux; async-test-lib main.

