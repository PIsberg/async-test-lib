package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Methods that return a future, for the construction weaver's return hook (#1741): one that builds
 * the future it returns, a getter that returns one its constructor built, and one that does either.
 */
public final class ReturnedFutureSample {

    private final CompletableFuture<String> kept = new CompletableFuture<>();

    /** {@return a future built here and returned} */
    public CompletableFuture<String> built() {
        return new CompletableFuture<>();
    }

    /** {@return the future the constructor built} */
    public CompletableFuture<String> held() {
        return kept;
    }

    /** {@return a future built here, under the type a generic method compiles to (#1804)} */
    public Object builtAsObject() {
        return new CompletableFuture<String>();
    }

    /** {@return the future the constructor built, under the type a generic method compiles to} */
    public Object heldAsObject() {
        return kept;
    }

    /**
     * {@return the kept future, or one built here}
     *
     * @param early whether to return the kept one
     */
    public CompletionStage<String> stage(boolean early) {
        if (early) {
            return kept;
        }
        return new CompletableFuture<>();
    }
}
