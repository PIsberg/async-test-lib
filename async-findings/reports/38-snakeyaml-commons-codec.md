# SnakeYAML 2.7 and commons-codec 1.23.0: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. snakeyaml 2.7 and commons-codec 1.23.0 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `snakeyaml/` and `commons-codec/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

## SnakeYAML 2.7: clean

`SnakeYamlProbeTest`, 6 x 100 = 600 bodies. Each body builds its own `Yaml` (the documented safe use, since `Yaml` itself is not thread-safe) over the library's shared static state (resolver patterns, tag tables): loads a document with ints, floats, booleans, null, a date, a nested flow list, `!!binary` and hex, compares the key set and the dump with a single-thread reference, and loads a per-body list whose values must come back exactly. All matched, nothing threw. Passed, no detector output.

## commons-codec 1.23.0: clean

`CodecProbeTest`, 6 x 100 = 600 bodies on shared `Soundex`, `DoubleMetaphone`, `Base64` and `BeiderMorseEncoder` instances (the last loads its rule files lazily) across ten names, plus SHA-512 `Crypt`, Base32 and Hex round trips, SHA-256 and MurmurHash3. Phonetic and crypt outputs equalled the setup-thread references; every round trip returned its input. Passed, no detector output.

## What this says

No library defect, no detector report of any tier. Not probed: SnakeYAML with a shared `Yaml` (documented not thread-safe), commons-codec `BaseNCodec` streams, and non-default `LoaderOptions` limits.

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only.
- The codec digest and MurmurHash checks compare a call with a repeat of itself, so they catch a throw or a non-deterministic result, not a wrong constant.
