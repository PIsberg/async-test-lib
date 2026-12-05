package com.example.agentfixture;

/**
 * Lucene's {@code StringField} shape (#1616): a constant set up by helper calls in the static
 * initializer. The JVM runs that initializer once, under the class's initialization lock, and
 * every thread that reads {@link #TYPE} afterwards sees what it wrote (JLS 12.4.2).
 */
public final class ClinitConfiguredHolder {

    public static final ClinitConfiguredType TYPE = new ClinitConfiguredType();

    static {
        TYPE.setOmitNorms(true);
        TYPE.freeze();
    }

    private ClinitConfiguredHolder() {
    }
}
