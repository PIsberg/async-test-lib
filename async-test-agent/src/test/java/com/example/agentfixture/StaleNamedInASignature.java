package com.example.agentfixture;

/** A class {@link StaleCallerSample} only names in a method's signature, so weaving that one must not load it. */
public class StaleNamedInASignature {

    private int asked;

    /** {@return how often it was asked} */
    public int asked() {
        return ++asked;
    }
}
