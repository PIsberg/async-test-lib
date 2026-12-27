# Shared XML Parser Example

This example demonstrates the **SharedXmlParserDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`XmlProcessor` holds a single shared `DocumentBuilder` instance.
`DocumentBuilder` is stateful and **not thread-safe**: its internal SAX parser, entity
resolver, error handler, and document locator are all mutable objects shared across
calls to `parse()`. Concurrent invocations corrupt each other's parse state, producing
garbled `Document` objects or throwing `SAXException`/`ConcurrentModificationException`
non-deterministically.

The same issue applies to `SAXParser`, `Transformer`, and `XPath` instances.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_parseXml_singleThread() throws Exception {
    XmlProcessor proc = new XmlProcessor(sharedBuilder);
    Document doc = proc.parse("<item><id>1</id></item>");
    assertNotNull(doc.getElementsByTagName("id").item(0)); // ✅ Passes
}
```

One thread, one parse at a time — the shared state is never contested. The test always
produces a correct `Document`.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.SHARED_XML_PARSER)
void part2_detectsSharedParser() {
    AsyncTestContext.sharedXmlParserDetector()
            .recordAccess(sharedBuilder, "DocumentBuilder", Thread.currentThread());
    try {
        new XmlProcessor(sharedBuilder).parse(String.format(XML_TEMPLATE, 1, "hello"));
    } catch (Exception corrupted) {
        // The shared parser may tear its own state and throw. That is the bug, but an exception that
        // left the body would fail the run before the detector's report.
    }
}
```

The detector reports (shortened):

```
SHARED XML PARSER DETECTED:
  - 'DocumentBuilder' instance accessed from 4 threads (async-test-worker-12,
    async-test-worker-13, ...) — XML parsers are not thread-safe; unsynchronized concurrent use
    causes corrupted parse results or ConcurrentModificationExceptions ...
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsSharedParser`
in `SharedXmlParserTest` and run them again: that test fails with the report above.
`part3_fixed_threadLocalBuilder_concurrent` is the same run on the fixed code,
and it passes.

## The Fix

```java
private static final ThreadLocal<DocumentBuilder> THREAD_LOCAL_BUILDER =
    ThreadLocal.withInitial(() -> {
        try { return DocumentBuilderFactory.newInstance().newDocumentBuilder(); }
        catch (Exception e) { throw new RuntimeException(e); }
    });
```

Or create a new `DocumentBuilder` per parse call — `DocumentBuilderFactory` is
thread-safe so instantiation is the only overhead.

## Severity

| Failure mode | Symptom |
|-------------|---------|
| Corrupted `Document` | Parse succeeds but returns wrong data — silent correctness bug |
| `SAXException` / `CME` | Parse throws intermittently — hard to reproduce under lower concurrency |
