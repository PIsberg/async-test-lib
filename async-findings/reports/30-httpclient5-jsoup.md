# Apache HttpClient 5.6.5 and jsoup 1.24.1: no defect found

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. jsoup 1.24.1 is the latest release in Maven Central metadata (read 2026-12-02). For HttpClient the metadata's `release` tag names 5.7-beta1, so I pinned **5.6.5**, the newest version with no alpha or beta suffix. Probes `httpclient5/` and `jsoup/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked for hard invariants: a connection pool (a reply returned to the wrong caller or a leaked lease is a correctness failure) and a parser plus sanitiser, where shared state would corrupt output.

## HttpClient 5.6.5 (`PoolingHttpClientConnectionManager`, max 4, against a local JDK `HttpServer`): clean

`HttpClientPoolProbeTest`, 6 x 60 = 360 requests, each to its own path and answered with that path: every caller got its own body, nothing threw, at most 4 connections leased at once (max seen 4), and the manager reported 0 leased and 0 pending at the end. Passed.

Detector output: AtomicityValidator (PROMPT) on `org.apache.hc.core5.pool.PoolEntry.state` and `PoolEntry.expiryDeadline`, the object the pool hands from one thread to the next. The same class as `DruidConnectionHolder.useCount` (report 25) and `PoolEntry.connection` in HikariCP (report 28). Not verified: no control.

## jsoup 1.24.1 (`Cleaner` over a shared `Safelist`, parse): clean

`JsoupSharedProbeTest`, 600 bodies, each parsing a fragment, cleaning it through one shared `Cleaner`, and parsing a second document: every cleaned string equalled the expected one byte for byte and nothing threw. Passed. (A first draft carried a self-comparison that could never fail; I removed it before the run reported here.)

Detector output: SharedCollectionDetector (PROMPT), two `HashMap` reports, "written by 1 thread, read by 6". Control E34 (`SetupPopulatedMapControlTest`: a `HashMap` filled in `@BeforeEach`, only read by the 6 body threads) is **silent**, so the report is not about a map filled in setup and read after, which is how the probe builds its `Safelist`. I did not trace which jsoup map it is, so I make no claim about it.

## What this says

- No library defect and no new false-positive class. E34 rules out one candidate explanation for the jsoup report and leaves the report itself unexplained.
- The pool probe covers one route and plain HTTP; the async client, TLS, connection eviction and `PoolingAsyncClientConnectionManager` were not probed.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The `PoolEntry` and jsoup `HashMap` reports were read, not reproduced or traced.
