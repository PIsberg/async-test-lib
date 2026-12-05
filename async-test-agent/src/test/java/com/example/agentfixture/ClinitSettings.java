package com.example.agentfixture;

/**
 * A settings object that is set up once and then frozen, the shape of Lucene's {@code FieldType}
 * (#1616). Its setters are ordinary methods, so the weaver cannot tell a call from a static
 * initializer from any other call.
 */
public final class ClinitSettings {

    private boolean omitNorms;
    private boolean frozen;

    public void setOmitNorms(boolean value) {
        checkIfFrozen();
        omitNorms = value;
    }

    public void freeze() {
        frozen = true;
    }

    public boolean omitNorms() {
        return omitNorms;
    }

    public boolean frozen() {
        return frozen;
    }

    private void checkIfFrozen() {
        if (frozen) {
            throw new IllegalStateException("frozen");
        }
    }

    /**
     * Builds and sets up its settings in a static initializer, as Lucene's {@code StringField}
     * does. The first thread to touch it runs the initializer; every other thread waits for that
     * to finish before it can see {@link #TYPE}.
     */
    public static final class Holder {
        public static final ClinitSettings TYPE = new ClinitSettings();

        static {
            TYPE.setOmitNorms(true);
            TYPE.freeze();
        }

        private Holder() {
        }
    }
}
