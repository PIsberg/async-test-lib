package se.deversity.asynctest.agent;

import com.example.agentfixture.NestedShapes;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A class woven after it loaded still knows what it is nested in.
 *
 * <p>That is an attribute of the class file, and the JVM takes one that lost it without a word. Dynamic Groovy walks from
 * a closure's class to its enclosing one on every call it links, and ended in a {@code NullPointerException}.
 *
 * <p>Its own class, since the agent installs at most once per JVM.
 */
@Tag("e2e")
class WeavingKeepsNestingTest {

    @Test
    @DisplayName("member, local and anonymous classes name the same enclosing class and method after an attach")
    void nestingSurvivesTheAttach() {
        NestedShapes shapes = new NestedShapes();
        List<Object> inAMethod = shapes.inAMethod();
        List<Class<?>> classes = List.of(NestedShapes.class, shapes.new Member().getClass(), inAMethod.get(0).getClass(),
                inAMethod.get(1).getClass(), shapes.inAField.getClass());
        List<String> before = classes.stream().map(WeavingKeepsNestingTest::nesting).toList();
        boolean supported;
        try {
            supported = ByteBuddyAgent.install() != null;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        PrintStream stderr = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            AsyncTestAgent.selfAttach("includes=com.example.agentfixture.NestedShapes,fields=true,debug=true");
        } finally {
            System.setErr(stderr);
        }

        for (Class<?> type : classes) {
            assertTrue(said.toString(StandardCharsets.UTF_8).lines()
                    .anyMatch(line -> line.equals("[ASYNC-TEST-AGENT] Instrumented " + type.getName())),
                    type.getName() + " was not woven, so it says nothing here:\n" + said.toString(StandardCharsets.UTF_8));
        }
        assertEquals(before, classes.stream().map(WeavingKeepsNestingTest::nesting).toList());
    }

    private static String nesting(Class<?> type) {
        return type.getName() + " in " + type.getEnclosingClass() + ", method " + type.getEnclosingMethod() + ", declared by "
                + type.getDeclaringClass() + ", host " + type.getNestHost() + ", simple name '" + type.getSimpleName()
                + "', anonymous " + type.isAnonymousClass() + ", local " + type.isLocalClass() + ", member "
                + type.isMemberClass() + ", flags " + type.getModifiers() + ", holds " + List.of(type.getDeclaredClasses());
    }
}
