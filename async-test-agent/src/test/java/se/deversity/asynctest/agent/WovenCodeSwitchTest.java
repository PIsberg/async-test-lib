package se.deversity.asynctest.agent;

import com.example.agentfixture.SwitchedBean;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.utility.JavaModule;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link WovenCodeSwitch} hands the JVM as it takes the agent's code out and puts it back (#2334). */
class WovenCodeSwitchTest {

    /** Outside the agent's own packages, which it ignores. */
    private static final Class<?> A = SwitchedBean.class;
    private static final Class<?> B = SwitchedBean.LoadedLate.class;

    /** The JVM's side: the classes it has loaded, the bytes each came with, and what each runs now. */
    private final Map<Class<?>, String> original = new HashMap<>();
    private final Map<Class<?>, String> running = new HashMap<>();
    private final Set<Class<?>> refused = new HashSet<>();
    private final List<String> weavings = new ArrayList<>();
    private final Weaving weaving = new Weaving();
    private final WovenCodeSwitch codeSwitch = new WovenCodeSwitch(weaving, jvm());

    /** Weaves every class of this test but one named in {@code ignored}, and numbers what it makes. */
    private final class Weaving extends ResettableClassFileTransformer.AbstractBase {

        private final Set<String> ignored = new HashSet<>();

        @Override
        public byte[] transform(Module module, ClassLoader loader, String name, Class<?> loaded, ProtectionDomain domain,
                                byte[] bytes) {
            if (ignored.contains(name)) {
                return null;
            }
            weavings.add(name);
            return ("woven " + weavings.size() + " from " + text(bytes)).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Iterator<AgentBuilder.Transformer> iterator(TypeDescription type, ClassLoader loader, JavaModule module,
                                                           Class<?> loaded, ProtectionDomain domain) {
            return Collections.emptyIterator();
        }

        @Override
        public boolean reset(Instrumentation inst, ResettableClassFileTransformer transformer,
                             AgentBuilder.RedefinitionStrategy strategy,
                             AgentBuilder.RedefinitionStrategy.DiscoveryStrategy discovery,
                             AgentBuilder.RedefinitionStrategy.BatchAllocator allocator,
                             AgentBuilder.RedefinitionStrategy.Listener listener) {
            return false;
        }
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private Instrumentation jvm() {
        return (Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Instrumentation.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAllLoadedClasses" -> original.keySet().toArray(new Class<?>[0]);
                    case "isModifiableClass" -> true;
                    case "retransformClasses" -> {
                        Class<?>[] types = (Class<?>[]) args[0];
                        if (Arrays.stream(types).anyMatch(refused::contains)) {
                            throw new UnmodifiableClassException("all of them or none");
                        }
                        for (Class<?> type : types) {
                            define(type, type);
                        }
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** Hands {@code type} to the transformer as the JVM does, on loading ({@code loaded} null) or again. */
    private void define(Class<?> type, Class<?> loaded) throws Exception {
        byte[] result = codeSwitch.transform(null, getClass().getClassLoader(), type.getName().replace('.', '/'), loaded,
                null, original.get(type).getBytes(StandardCharsets.UTF_8));
        running.put(type, result == null ? original.get(type) : text(result));
    }

    private void load(Class<?> type, String bytes) throws Exception {
        original.put(type, bytes);
        define(type, null);
    }

    @Test
    void aClassGetsItsOwnBytesBackAndIsWovenAgain() throws Exception {
        load(A, "a");
        assertEquals("woven 1 from a", running.get(A));

        assertEquals(1, codeSwitch.applyAsInt(true));
        assertEquals("a", running.get(A));

        assertEquals(1, codeSwitch.applyAsInt(false));
        assertEquals("woven 2 from a", running.get(A));
    }

    @Test
    void askingForWhatIsAlreadySoChangesNothing() throws Exception {
        load(A, "a");
        assertEquals(0, codeSwitch.applyAsInt(false));
        codeSwitch.applyAsInt(true);
        assertEquals(0, codeSwitch.applyAsInt(true));
        assertEquals("a", running.get(A));
    }

    @Test
    void itWeavesEachClassOnceMoreHoweverOftenItSwitches() throws Exception {
        load(A, "a");
        for (int i = 0; i < 5; i++) {
            codeSwitch.applyAsInt(true);
            codeSwitch.applyAsInt(false);
        }
        assertEquals("woven 2 from a", running.get(A));
        assertEquals(2, weavings.size(), weavings.toString());
    }

    @Test
    void anotherAgentsNewBytesAreWovenAfresh() throws Exception {
        load(A, "a");
        codeSwitch.applyAsInt(true);
        codeSwitch.applyAsInt(false);
        original.put(A, "a with probes"); // what the agents before this one hand on
        codeSwitch.applyAsInt(true);
        codeSwitch.applyAsInt(false);
        assertEquals("woven 3 from a with probes", running.get(A));
    }

    @Test
    void aClassWovenAgainForAnotherReasonKeepsThatWeaving() throws Exception {
        load(A, "a");
        codeSwitch.applyAsInt(true);
        codeSwitch.applyAsInt(false);
        define(A, A); // its wait helper turned up (#715)
        assertEquals("woven 3 from a", running.get(A));

        codeSwitch.applyAsInt(true);
        define(A, A); // and one that turns up while the code is out weaves nothing now
        assertEquals("a", running.get(A));
        codeSwitch.applyAsInt(false);
        assertEquals("woven 4 from a", running.get(A));
    }

    @Test
    void aClassLoadedWhileTheCodeIsOutIsWovenWhenItIsPutBack() throws Exception {
        load(A, "a");
        codeSwitch.applyAsInt(true);
        load(B, "b");
        assertEquals("b", running.get(B));

        assertEquals(2, codeSwitch.applyAsInt(false));
        assertTrue(running.get(B).matches("woven \\d from b"), running.toString());
    }

    @Test
    void aClassTheAgentLeavesAloneIsNotTouched() throws Exception {
        weaving.ignored.add(B.getName().replace('.', '/'));
        load(A, "a");
        load(B, "b");
        running.remove(B);

        assertEquals(1, codeSwitch.applyAsInt(true));
        assertEquals(1, codeSwitch.applyAsInt(false));
        assertFalse(running.containsKey(B), "never handed to the JVM");
    }

    @Test
    void oneTheJvmRefusesCostsTheOthersNothingAndIsNamedWhenItStaysPlain() throws Exception {
        load(A, "a");
        load(B, "b");
        assertEquals(2, codeSwitch.applyAsInt(true));
        refused.add(B);

        PrintStream stderr = System.err;
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        System.setErr(new PrintStream(said, true, StandardCharsets.UTF_8));
        try {
            assertEquals(1, codeSwitch.applyAsInt(false));
        } finally {
            System.setErr(stderr);
        }

        assertTrue(running.get(A).startsWith("woven"), running.toString());
        String line = said.toString(StandardCharsets.UTF_8);
        assertTrue(line.contains("Could not re-weave") && line.contains(B.getName()), line);
    }
}
