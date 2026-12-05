package com.example.agentfixture;

/**
 * {@link ClinitConfiguredType}'s twin, set up during the run instead, by every worker with no lock:
 * the same calls outside a static initializer, which must still be reported (#1616).
 */
public final class RunConfiguredType {

    public static final RunConfiguredType SHARED = new RunConfiguredType();

    private boolean omitNorms;
    private boolean frozen;

    public void setOmitNorms(boolean value) {
        checkIfFrozen();
        omitNorms = value;
    }

    public void freeze() {
        frozen = true;
    }

    private void checkIfFrozen() {
        if (frozen) {
            throw new IllegalStateException("this FieldType is already frozen and cannot be changed");
        }
    }

    public boolean omitNorms() {
        return omitNorms && frozen;
    }
}
