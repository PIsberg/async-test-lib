package se.deversity.asynctest.agent;

import com.example.agentfixture.ClinitTableHolder;
import com.example.agentfixture.InitializerHelperNestHost;
import com.example.agentfixture.InitializerHelperShapes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which private methods only a static initializer reaches, and so are spared like the initializer
 * itself (#1616). FreeMarker fills a plain {@code HashMap} through {@code putBI}, which only its
 * static initializer calls, and the woven {@code put} inside it read as a shared write.
 */
class CollectionAccessWeaverInitializerHelpersTest {

    @Test
    void aHelperOnlyTheInitializerCallsIsSpared() throws IOException {
        assertEquals(Set.of("put(Ljava/lang/String;I)V"),
                CollectionAccessWeaver.initializerOnlyHelpers(bytesOf(ClinitTableHolder.class)));
    }

    @Test
    void onlyWhatNothingElseCanReachIsSpared() throws IOException {
        assertEquals(Set.of("fill(I)V", "add(Ljava/lang/String;)V"),
                CollectionAccessWeaver.initializerOnlyHelpers(bytesOf(InitializerHelperShapes.class)),
                "fill and add only run inside the initializer; alsoAtRunTime is called by a public "
                        + "method, handedOut escapes as a method reference, unused is not reached");
    }

    @Test
    void aNestHostSparesNothing() throws IOException {
        assertEquals(Set.of(),
                CollectionAccessWeaver.initializerOnlyHelpers(bytesOf(InitializerHelperNestHost.class)),
                "its nested class calls put directly at run time, from code this analysis never reads");
    }

    private static byte[] bytesOf(Class<?> type) throws IOException {
        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            return in.readAllBytes();
        }
    }
}
