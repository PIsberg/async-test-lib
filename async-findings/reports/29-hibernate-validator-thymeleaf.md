# Hibernate Validator 9.2.0.Final and Thymeleaf 3.1.7: no defect found, a tenth async-test-lib false-positive class

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Both libraries are the latest releases in Maven Central metadata (read 2026-12-02), with Expressly 6.0.0 as Hibernate Validator's expression language. Probes `hibernate-validator/` and `thymeleaf/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, 6 threads, license mock mode. Each probe ran once.

Picked because both build metadata lazily and cache it in shared structures on first use, which is where a race produces a wrong answer or an exception rather than a slow one.

## Hibernate Validator 9.2.0.Final: clean, one async-test-lib false positive

`ValidatorSharedProbeTest`, 6 x 100 = 600 bodies on one shared `Validator`, four bean classes whose metadata is first built under the race (five constraint kinds, container-element constraints, a valid bean) plus `validateProperty`. Every call returned the exact expected violation count (2, 2, 3, 0, 1), nothing threw. Passed.

**Detector false positive, reproduced: SharedCollectionDetector (PROMPT) reports `Collections$SetFromMap` as "write operations from 6 threads ... DATA CORRUPTION RISK".** The set is `ValueExtractorResolver.nonContainerTypes = Collections.newSetFromMap(new ConcurrentHashMap<>())` (hibernate-validator-9.2.0.Final-sources, `ValueExtractorResolver.java:51`), which is thread-safe by construction. Control E32 (the same set as a field, `controls-1150/SetFromMapControlTest`) fires identically, and E33 (the same wrapper over a plain `HashMap`, `SetFromMapPlainControlTest`) fires too, so the detector reacts to the wrapper and does not look at what backs it. Filed as #1690 ([P3]). Five more reports, "ArrayList written by 1 thread, read by 6 threads", were not traced.

## Thymeleaf 3.1.7.RELEASE: clean

`ThymeleafSharedEngineProbeTest`, 600 bodies on one `TemplateEngine` with the template cache on, rendering an `th:each` list and an `th:if`/`th:unless` pair, with `clearTemplateCache()` every 20th body. Every output equalled the expected string exactly and nothing threw. Passed.

Detector output, all PROMPT and none verified: AtomicityValidator on lazily computed fields of cached template events (`AbstractTextualTemplateEvent.computedContentIsWhitespace` and `computedContentIsInlineable`, `Attributes.associatedProcessorCount`, `VariableExpression.cachedExpression`), and four SharedCollectionDetector reports on an `EnumMap` "written by 1 thread, read by 6". The first group is the idempotent lazy-cache idiom, and the output stayed exact, so I read them as benign; I did not read the Thymeleaf source or build a control, so I make no claim either way.

## What this says

- No library defect. The false-positive count is now ten classes; this one is a common idiom, which is why #1690 is ranked above its sibling #1685.
- Evidence is limited to what ran: one `Validator` and one engine, default configuration. Custom `ConstraintValidator`s, `ValidatorFactory` shutdown while validating, and Thymeleaf's other template modes and resolvers were not probed.

## Not verified

- One run of each probe under the agent, JDK 27 only, 1.15.0 only.
- The Thymeleaf lazy-field reports, the `ArrayList` reports and the `EnumMap` reports were read, not reproduced.
- The detector's cause for #1690 is a guess; I did not read it.
