package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The Deflater and Inflater {@code close()} rows join the shared-instance table only on a JDK whose
 * types declare {@code close()} (JDK 25+); before it, a {@code close()} on one is a user subclass's
 * own, which a row would replace with {@code end()} (#2250 review). Both branches run here, whatever
 * the JDK the suite runs on.
 */
class CollectionAccessWeaverAppendedWhenTest {

    @Test
    void theRowsJoinWhereTheJdkDeclaresClose() {
        assertEquals(List.of("put", "deflaterClose", "inflaterClose"),
                CollectionAccessWeaver.appendedWhen(true, List.of("put"),
                        List.of("deflaterClose", "inflaterClose")));
    }

    @Test
    void theTableStaysAsItIsWhereItDoesNot() {
        assertEquals(List.of("put"),
                CollectionAccessWeaver.appendedWhen(false, List.of("put"),
                        List.of("deflaterClose", "inflaterClose")));
    }
}
