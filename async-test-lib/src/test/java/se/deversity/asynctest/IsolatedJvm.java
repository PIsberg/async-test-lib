package se.deversity.asynctest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.junit.jupiter.api.Tag;

/**
 * Marks a test class that needs a JVM to itself, because it changes the JVM in a way it cannot undo
 * or asserts something only a fresh JVM shows. Examples: threads left deadlocked for good, a
 * virtual thread that pins its carrier, an allocation budget the JIT's view of earlier classes moves.
 *
 * <p>Every other class shares its JVM with the classes that ran before it (#2336). The
 * {@code isolated-jvm} execution in async-test-lib/pom.xml and Gradle's {@code isolatedTest} task
 * run the tagged ones, one JVM each, at about 0.75 s a class. So prefer cleaning up: what
 * {@link SharedJvmGuard} compares can always be put back.
 *
 * <p>{@link E2E} implies this annotation. {@code IsolatedJvmTagGuardTest} requires it on the classes
 * known to need it, and pins that both builds read the tag.
 */
@Target({ElementType.TYPE, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Tag("isolated-jvm")
public @interface IsolatedJvm {

    /** {@return what the class does to its JVM, or needs from it, that rules out sharing one} */
    String value();
}
