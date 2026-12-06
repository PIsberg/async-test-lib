# Apache Pekko 2.0.0: circuit breaker half-open and scheduler cancel held (no defect found)

Build: `org.apache.pekko:pekko-actor_2.13` and `pekko-stream_2.13` 2.0.0 (latest on Maven Central, lastUpdated 2026-11-05), JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/pekko](../probes/pekko). No `@AsyncTest` run was made for this library (see Not verified).

Picked for severity: an actor toolkit whose `CircuitBreaker` and `Scheduler` are used from many threads; a breaker that lets many calls through half-open, or a cancel that returns true while the task runs, would be wrong behaviour on the failure path.

## Result

No finding.

| Probe | Setup | Result |
|---|---|---|
| `Breaker` | open the breaker with one failure, wait 150 ms (reset timeout 30 ms), release 1, 16 or 64 threads at once; count calls that ran the protected body | 1 body call in 50 of 50 rounds (1 thread), 500 of 500 (16 threads, two runs), 500 of 500 (64 threads); the rest failed fast with `CircuitBreakerOpenException`; no other exception |
| `Sched` | `scheduleOnce` 20 ms ahead, `cancel()` from another thread about 19 ms later; 3,000 tasks | `cancel()` true 2, ran 2,998, ran although `cancel()` true 0, `cancel()` false but never ran 0 |
| `Sched` | same, 12 ms | `cancel()` true 7, ran 2,993, ran although true 0, false but never ran 0 |

The scheduler runs only show that `cancel()` loses the race by a few ms almost every time (2 and 7 wins of 3,000), so the case that matters, a cancel that wins, was exercised 9 times. That is thin evidence.

## Probe errors that looked like findings

With a 45 ms wait after opening a breaker with a 30 ms reset timeout, 22 of 50 single-thread rounds ran the body 0 times and 2 to 7 of 300 rounds with 16 threads ran it twice. The scheduler had not yet moved the breaker to half-open (0 runs), and a half-open call that finished in 5 ms closed the breaker so later threads ran normally (2 runs). Both are documented behaviour. With a 150 ms wait: exactly 1 run in every round.

## Upstream search

Not done: no defect to compare.

## async-test-lib

Not run for this library in this iteration (usage limit); no issue filed.

## Running it

```bash
cd async-findings/probes/pekko
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -cp "$CP" com.example.Breaker
java -Dtasks=3000 -cp "$CP" com.example.Sched
```

## Not verified

- Any `@AsyncTest` run, agent off, default or `fields=true;collections=true`.
- Actors, `ask` timeouts, stash, supervision, streams, `BackoffSupervisor`, `gracefulStop`, remote and cluster modules.
- Other OSes and JDKs; async-test-lib main.

