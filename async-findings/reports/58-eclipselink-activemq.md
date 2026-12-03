# EclipseLink 5.0.2 and ActiveMQ 6.4.0 held; two async-test-lib defects found on the way (P1, P2)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. eclipselink 5.0.2, jakarta.persistence-api 3.2.0, H2 2.5.252; activemq-broker, activemq-client and activemq-kahadb-store 6.4.0; versions read from Maven Central metadata 2026-12-03. Probes `eclipselink/` and `activemq/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a JPA provider that loses an update or serves a stale row from its shared cache, and a broker that loses or duplicates a committed message.

## EclipseLink: held

8 threads, 50 rounds. Each body adds one to one of four `@Version` counters (retrying on refusal), reads it back through a new entity manager, and persists five items with generated ids. Weaving off, shared cache on (default).

| Check | Result, 5 of 5 runs |
|---|---|
| Increments committed, in the database, through the shared cache | 400, 400, 400 |
| Reads older than the body's own commit | 0 |
| Items persisted, distinct ids, rows | 2000, 2000, 2000 |

What the library said:

| Finding | Judgement |
|---|---|
| `NonAtomicConcurrentMapUpdateDetector` **VERDICT**, get-then-put on the update-call cache (5 of 5 runs) | Not a defect. `ExpressionQueryMechanism.prepareUpdateObject` fills a statement cache on a miss; every reader clones what it gets, so an overwritten entry loses nothing. Second real instance of [#1693](https://github.com/PIsberg/async-test-lib/issues/1693), which I moved from P4 to P3 |
| `InterruptSwallowingDetector` FACT in `ConcurrencyManager.acquireWithWait`, `AbstractSession.retrieveCacheKey`, `UnitOfWorkIdentityMapAccessor.getAndCloneCacheKeyFromParent` | Accurate as stated: read in the sources, none restores the interrupt flag. No effect was provoked |

## ActiveMQ Classic with KahaDB: held

8 threads. Each body sends five persistent messages in a transaction, receives up to four in another (rolling a first attempt back every third body), and the broker is restarted from its store before the final drain. With `ATOMICITY_VIOLATIONS` excluded (see below), 2 of 2 runs: 1000 sent, 1000 consumed, 464 of them drained after the restart, 66 rollbacks, **0 lost, 0 committed twice**.

`ActiveMQMessageConsumer.waitForRedeliveries` catches `InterruptedException` and breaks without restoring the flag (FACT, accurate as read). `MissedSignalDetector` reported at PROMPT. `SpuriousWakeupDetector` reported a FACT whose waiting code I did not identify.

## async-test-lib: a permitted repeated countDown() is a VERDICT [#1767, P1]

On ActiveMQ, `LatchMisuseDetector` graded "countDown() called 5 times for initial count 1" as VERDICT. `PrefetchSubscription` counts a one-shot latch down on every dispatch, which `CountDownLatch` documents as harmless at zero. Library-free: `controls-1150` E41 (count down in the body and again in `finally`) reports VERDICT, E42 (once) is silent; same on main at f8d67b0f6.

## async-test-lib: the atomicity detector's cost grows quadratically with rounds [#1768, P2]

The ActiveMQ probe ran out of time with `detectAll`:

| ActiveMQ probe | Rounds done | Time |
|---|---|---|
| `detectAll` | 11 of 25 | 180 s budget used up |
| `detectAll`, longer budget | 15 of 25 | 400 s budget used up, 540 s test elapsed |
| `ATOMICITY_VIOLATIONS` excluded | 25 of 25 | 28 to 30 s |

In 11 of 12 thread dumps of the slow run the runner was in `AtomicityValidator.releaseConfinedOwnersLocked` at the start of a round. Library-free (`controls-1150` E43, and E44 with the detector excluded), 400 rounds: 25.9 s against 1.9 s on 1.15.0, 24.1 s against 1.8 s on main. The committed controls are set to 400 rounds.

## Not verified

- Windows, JDK 27, one JVM. EclipseLink: H2 only, no weaving, no cache coordination across nodes.
- ActiveMQ: an orderly stop and restart, not a killed process; `vm://` transport only; queues, not topics.
- Heap growth of the field history was not measured.
- EclipseLink and ActiveMQ interrupt handling was not reported upstream.
