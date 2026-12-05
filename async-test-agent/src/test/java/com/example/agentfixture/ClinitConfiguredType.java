package com.example.agentfixture;

/**
 * Shaped like Lucene's {@code FieldType}: set up through setters, then only read (#1616).
 * {@link ClinitConfiguredHolder}'s static initializer is the one place that sets it up.
 */
public final class ClinitConfiguredType {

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
