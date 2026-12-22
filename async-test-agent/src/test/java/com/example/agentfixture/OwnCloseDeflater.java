package com.example.agentfixture;

import java.util.zip.Deflater;

/**
 * A {@code Deflater} subclass with a {@code close()} of its own (#2250 review). Before JDK 25
 * {@code Deflater} has no {@code close()}, so this one is the user's, and the agent must let it run:
 * a substitution that ended the stream in its place skipped whatever else it does.
 */
public final class OwnCloseDeflater extends Deflater implements AutoCloseable {

    private boolean closed;

    @Override
    public void close() {
        closed = true;
        end();
    }

    /** {@return whether a woven {@code close()} on one ran this class's own} */
    public static boolean closeRunsItsOwn() {
        OwnCloseDeflater deflater = new OwnCloseDeflater();
        deflater.close();
        return deflater.closed;
    }
}
