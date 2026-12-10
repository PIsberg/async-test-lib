package com.example.agentfixture;

import java.io.Closeable;
import java.io.IOException;
import java.io.StringReader;

/** The {@code close()} call shapes {@code LockOwnerCloseWeaver} must tell apart (#1986). */
public class CloseCallShapes implements AutoCloseable {

    /** Through {@code AutoCloseable}, as a try-with-resources on that type compiles. */
    public static void closeAnAutoCloseable(AutoCloseable closeable) throws Exception {
        closeable.close();
    }

    /** Through {@code Closeable}. */
    public static void closeACloseable(Closeable closeable) throws IOException {
        closeable.close();
    }

    /** Through a type outside the JDK, as Chronicle's context is closed. */
    public static void closeAContext(ClosingQueryContext context) {
        context.close();
    }

    /** Through a JDK class, which releases no lock a user took. */
    public static void closeAReader(StringReader reader) {
        reader.close();
    }

    @Override
    public void close() {
        // nothing held
    }

    /** A subclass whose close() calls its superclass's: an INVOKESPECIAL, not a second close. */
    public static final class Sub extends CloseCallShapes {
        @Override
        public void close() {
            super.close();
        }
    }
}
