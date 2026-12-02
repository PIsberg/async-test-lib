# BouncyCastle 1.87 and commons-lang3 3.22.0 `FastDateFormat`: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. bcprov-jdk18on 1.87 is the newest release without a pre-release suffix in Maven Central metadata (read 2026-12-02); commons-lang3 3.22.0 as in report 26. Probes `bouncycastle/` and `lang3/Lang3FastDateProbeTest`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked after iteration 35 for the same reason MINA paid off: shared helper objects that look cheap to reuse. BouncyCastle builds fixed-point multiplier tables for a curve lazily on first use; `FastDateFormat` is documented thread-safe and keeps a shared instance cache and a per-pattern parser cache.

## BouncyCastle 1.87: clean

`BouncyCastleSharedCurveProbeTest`, 6 x 50 = 300 bodies on shared curve parameters (`CustomNamedCurves` secp256r1, whose precomputation is built under the race) and shared key pairs: each body multiplies the generator by one of eight 200-bit-plus scalars and compares the encoded point with a reference computed on the setup thread from a second copy of the curve (`NISTNamedCurves`), runs ECDH between two shared key pairs and compares the secret with the setup thread's, hashes a fixed input with SHA-256, and signs and verifies one message with ECDSA. Every point, secret and digest matched, every signature verified, nothing threw. Passed. No detector output at all. The run took 24.8 s under the agent for 300 bodies; I did not time it without the agent, so I make no claim about the cost.

## commons-lang3 3.22.0 `FastDateFormat`: clean

`Lang3FastDateProbeTest`, 6 x 100 = 600 bodies across four patterns and two time zones: `format` then `parse` then `format` again returned the same string, and `getInstance` for the same (pattern, zone, locale) returned the same cached instance every time. Passed. One SharedCollectionDetector report (PROMPT), not traced.

## What this says

No library defect, no new false-positive class, no VERDICT-tier report. Not probed: BouncyCastle's `SecureRandom` and DRBG paths, RSA key generation, and the TLS stack; `FastDateFormat.parse` of malformed input under load.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only; BouncyCastle 1.87 as named by the metadata, not checked against its release notes.
- The one SharedCollectionDetector report was read, not traced.
