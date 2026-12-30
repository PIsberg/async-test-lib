package se.deversity.asynctest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.junit.jupiter.api.Tag;

/**
 * Marks a test class as end-to-end: it drives the full engine (the JUnit Platform via
 * {@code EngineTestKit} against nested {@code @AsyncTest} dummies) rather than exercising
 * one unit. Tagged classes are excluded from the default local {@code mvn test} and
 * {@code gradlew test} runs and run in CI and under {@code -P e2e}.
 *
 * <p>A meta-annotation rather than a raw {@code @Tag("e2e")} so a typo cannot silently
 * reclassify a class; {@code E2eTagGuardTest} pins the tag id and the tag set. Background:
 * docs/analysis/test-profiles-and-detector-gaps.md.
 *
 * <p>Such a class gets a JVM of its own ({@link IsolatedJvm}): the engine it drives reads and sets
 * JVM-wide state, from the uncaught exception handler to the licence gate's once-per-JVM check.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Tag("e2e")
@IsolatedJvm("drives the whole engine, which sets JVM-wide state")
public @interface E2E {
}
