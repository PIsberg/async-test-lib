# nimbus-jose-jwt 10.11 and jjwt 0.13.0: no high or critical defect; one low-severity stale answer during key rotation

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. nimbus-jose-jwt 10.11 and jjwt (api, impl, jackson) 0.13.0 are the release versions in Maven Central metadata (read 2026-12-02). Probes `nimbus-jose-jwt/` and `jjwt/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode.

Both were picked for severity: a concurrency defect on this path would mean a forged token accepted, one user's claims returned to another, or a reused AES-GCM IV.

## Shared signers, verifiers, parsers and encrypters: clean

`NimbusProbeTest` (6 x 60 = 360 bodies): shared RS256, ES256 and HS512 signers and verifiers, a shared `DefaultJWTProcessor`, a shared `DirectEncrypter` and `DirectDecrypter` (A256GCM). `JjwtProbeTest` (360 bodies): shared HS512, RS256, ES256 and A256GCM keys and four shared `JwtParser` instances.

After each run: every token carried its own subject, 0 tokens with another token's signature were accepted, 360 distinct IVs for 360 encryptions, nothing threw. No detector output. The nimbus probe passed 4 of 4 runs that reached it, jjwt ran once.

## nimbus-jose-jwt caching JWKSource: a published key can be missed once

`NimbusJwkCacheProbeTest` rotates keys (60 publications) under a caching `JWKSource` with a 60 ms time to live, refresh ahead, and no rate limit. Invariant: a key published before a lookup starts is found by that lookup. It failed in 1 of 3 runs (1 miss in 720 lookups); the source was never entered by two threads at once. No detector reported anything.

`nimbus-jose-jwt/plain/StaleRefresh.java` reproduces it without async-test-lib and without an agent, 5 of 5 runs, with refresh ahead off:

1. Thread A looks up an unknown key id. Its refresh takes a snapshot of the key set and is still in flight.
2. Key `k1` is published.
3. Thread B looks up `k1`. The cache does not hold it, so B asks for a refresh and waits behind A.
4. A's fetch is cached. B sees that the cached set changed, takes it as the refresh it asked for, and returns no key. It does not fetch again. A second lookup fetches and finds `k1`.

The cause, from the 10.11 sources: `JWKSetBasedJWKSource.get` refreshes once with `referenceComparison(oldSet)`, which is satisfied by any newer set object, including one fetched before the lookup began (`CachingJWKSetSource.loadJWKSetBlocking`).

**Severity: low [P4].** The effect is one valid token refused, and only when its key was published while another refresh was in flight. It fails closed: nothing invalid is accepted. Providers that publish a key before signing with it, as rotation guidance asks, do not hit it. Sharing one in-flight fetch is also a reasonable design, so this may be intended. Not reported upstream.

## What this says

No high or critical finding. Nothing from async-test-lib to file: no false positive and no crash on either library.

## Not verified

- JDK 27 only, 1.15.0 only.
- The repro uses `rateLimited(false)`. The builder's default rate limiting, outage tolerance and retrying were not exercised against it.
- How much of either library the agent wove was not measured; a silent run is not evidence that every access was seen.
- Not probed: nimbus `RemoteJWKSet` over HTTP, RSA-OAEP and ECDH-ES encryption, jjwt key locators.
