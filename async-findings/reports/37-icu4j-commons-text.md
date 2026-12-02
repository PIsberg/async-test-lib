# ICU4J 79.1 and commons-text 1.15.0: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. icu4j 79.1 and commons-text 1.15.0 are the newest releases without a pre-release suffix in Maven Central metadata (read 2026-12-02). Probes `icu4j/` and `commons-text/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked because both build lazily initialised shared state on first use (ICU resource bundles, factories and caches; commons-text's interpolator lookups).

## ICU4J 79.1: clean

`Icu4jSharedProbeTest`, 6 x 60 = 360 bodies across 8 locales (en_US, sv_SE, de_DE, ja_JP, ar_EG, hi_IN, tr_TR, th_TH), with references computed on the setup thread: number formatting, collation sort of ten words, a plural `MessageFormat`, transliteration of Cyrillic, CJK and accented text with `Any-Latin; Latin-ASCII`, and NFC normalisation. Every result equalled its reference, nothing threw. Passed. One AtomicityValidator report (PROMPT), not traced. The run took 23.4 s under the agent; I did not time it without the agent.

## commons-text 1.15.0: clean

`CommonsTextSharedProbeTest`, 6 x 100 = 600 bodies: a shared `StringSubstitutor` with a default value, a fresh interpolator using the `base64Encoder` lookup, shared `LevenshteinDistance`, `JaroWinklerSimilarity` and `FuzzyScore` over an 8 x 8 word matrix, and `escapeHtml4`. All equal the setup-thread references. Passed. One SharedCollectionDetector report (PROMPT), not traced.

## What this says

No library defect, no VERDICT-tier report, no new false-positive class. Not probed: ICU's `DateFormat` and `DateTimePatternGenerator`, `BreakIterator`, and commons-text's `TextStringBuilder` and `StrTokenizer` shared across threads (not documented thread-safe).

## Not verified

- One run of each probe, JDK 27 only, 1.15.0 only.
- The two PROMPT-tier reports were read, not traced.
