# Spring Security 7.2.0: maximumSessions = 1 lets one user hold six sessions [high, known upstream]; Tink 1.24.0: clean; async-test-lib: 100x slowdown under fields=true [#1729]

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. spring-security-web and -crypto 7.2.0, spring-test 7.1.0, jakarta.servlet-api 6.1.0 and Tink 1.24.0 from Maven Central metadata, read 2026-12-02. Probes `spring-security/` and `tink/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode.

## Spring Security: the concurrent-session limit does not hold [high]

`MaxSessionsProbeTest` (6 x 100 = 600 bodies, one user per round): `maximumSessions = 1`, `exceptionIfMaximumExceeded = true`, a `ConcurrentSessionControlAuthenticationStrategy` and a `RegisterSessionAuthenticationStrategy` composed as session management composes them. After the run, 87 of 100 users held more than one live session, up to 6.

`spring-security/plain/ConcurrentLogins.java` reproduces it with Spring Security only, 1000 users per row, 3 runs:

| Simultaneous logins | Users over the limit | Most live sessions |
|---|---|---|
| 2 | 821, 867, 850 of 1000 | 2 |
| 6 | 651, 790, 770 of 1000 | 6 |

From the 7.2.0 sources: the strategy reads `sessionRegistry.getAllSessions(principal, false)`, decides, and returns; registration happens in the next strategy. Nothing holds a lock across the two.

**Impact:** a configured security control (one session per account) is bypassed by sending logins at the same moment, which anyone holding the password can do. The repro releases the threads on a barrier, so these rates are the worst case, not what users hit by chance. It does not let anyone in without the password. **Known upstream:** spring-security #18155 and #3121 are open.

**What found it:** the probe's invariant. No detector reported anything: each registry call is thread safe and the defect is the gap between two of them, the shape #1615 describes for a non-`Map` API.

## A probe mistake, and what caught it

The first run reported NonAtomicConcurrentMapUpdateDetector (VERDICT) on `SessionRegistryImpl` keyed by session id, with several threads per id. That was the probe's fault: spring-test's `MockHttpSession` numbers sessions with an unsynchronised `static int nextId++`, so mock sessions shared ids. The detector was right about what it saw. With ids assigned by the probe the reports are gone and 87 of 100 users are still over the limit (99 of 100 with the colliding ids).

## Spring Security crypto: clean

`PasswordProbeTest` (6 x 10 = 60 bodies): shared BCrypt and delegating encoders at cost 4, shared `Encryptors.delux` and `Encryptors.text`. Own password matched, another never did, own text came back. One PROMPT-tier LivelockDetector report on the earlier, timed-out run, not investigated.

## async-test-lib: fields=true and a hot loop [#1729]

The first `PasswordProbeTest`, with a cost-10 delegating encoder, finished 0 of 30 rounds in 300 s and reported "Possible deadlock, starvation, or visibility issue". It was neither. `BcryptCostTest`, one thread, cost 6, two runs:

| Where | ms per hash |
|---|---|
| no agent, warm | 4 to 6 |
| woven, plain `@Test` | 540 to 567 |
| woven, `@AsyncTest` with `detectAll` | 1464 to 2270 |

Filed as #1729 [P3]. Where the time goes was not profiled.

## Tink: clean

`TinkProbeTest` (6 x 100 = 600 bodies): registration from every thread; shared AES-256-GCM, AES-256-EAX, XChaCha20-Poly1305, HMAC and ECDSA primitives. Own plaintext came back, wrong associated data and wrong tags and signatures were refused, no nonce repeated, nothing threw, no detector report. One run.

## Not verified

- JDK 27 only, 1.15.0 only.
- The reactive session limit (`ReactiveSessionRegistry`), Spring Session backed registries and a full servlet filter chain were not run.
- Not probed in Tink: streaming AEAD, hybrid encryption, keysets with several keys.
