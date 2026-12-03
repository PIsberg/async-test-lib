# Nitrite 5.4.2 and EclipseStore 4.3.0: no high or critical defect, one async-test-lib wording defect (#1757)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. nitrite and nitrite-mvstore-adapter 5.4.2, storage-embedded 4.3.0, read from Maven Central metadata 2026-12-03. Probes `nitrite/` and `eclipsestore/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a unique index that admits two, and a store that loses what it reported saved.

## Nitrite: the unique index held

`NitriteUniqueProbeTest` (8 x 100 = 800 bodies), in-memory database, eight threads insert the same address at once: 100 accepted, 700 refused, 100 documents, 0 duplicate addresses, 0 addresses with two winners, the index finds each exactly once. One run.

`InterruptMonitor` and `InterruptSwallowingDetector` (FACT) reported `SnowflakeIdGenerator.getId:92`. Read in the 5.4.2 sources: a real empty `catch (InterruptedException ignore)`, around a sleep taken only when the system clock has gone backwards. Low; the run never entered it.

## EclipseStore: everything stored came back

`StoreProbeTest` (8 x 40 = 320 bodies), each thread of a round appends to a list of its own and stores it on one shared storage manager: 1600 entries written, 1600 found after shutdown and restart, 0 damaged, nothing thrown. No detector report. One run.

## async-test-lib: "InterruptedException caught" for a catch that never ran [P3, #1757]

`nitrite/src/test/java/com/example/NeverCaughtTest.java` has a swallowing catch behind a flag that is always false. On 1.15.0 and on main c604e0983 (built jar checked on the class path), `InterruptMonitor` (FACT) prints "InterruptedException caught at ...NeverCaughtTest.next:16". Nothing was caught. The finding is judged from bytecode, as the javadoc says, and `InterruptSwallowingDetector` words the same site correctly ("The catch of InterruptedException at ... its method ran").

## What this says

No high or critical finding in either library.

## Not verified

- JDK 27 only.
- Nitrite: in-memory only; the file store, transactions, concurrent update and remove, and index rebuild were not probed.
- EclipseStore: concurrent modification of one object graph without application locking is outside its contract and was not probed; neither were lazy references, housekeeping under load or a crash during a store.
- Whether the Flyway catches in iteration 51 were entered under the agent is not shown by their report lines; the plain repro there showed the behaviour for schema creation.
