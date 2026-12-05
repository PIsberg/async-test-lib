package com.example.agentfixture;

/**
 * {@link ClinitConfiguredType}'s twin, set up during the run instead, by every worker with no lock:
 * the same setters outside a static initializer, which must still be reported (#1616). It has no
 * frozen check, so every worker writes on every call: with one, the first freeze stopped every
 * other worker's write, and whether one writer raced depended on timing.
 */
public final class RunConfiguredType {

    public static final RunConfiguredType SHARED = new RunConfiguredType();

    private boolean omitNorms;
    private boolean frozen;

    public void setOmitNorms(boolean value) {
        omitNorms = value;
    }

    public void freeze() {
        frozen = true;
    }

    public boolean omitNorms() {
        return omitNorms && frozen;
    }
}
