package se.deversity.asynctest.example;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Takes orders and tells whoever waits for one when it is confirmed.
 *
 * <p>{@link #confirmInsideTheLock} completes the future with the desk's lock held, so every function
 * registered on it runs in there. {@link #confirm} is the fix: it takes the future out under the lock
 * and completes it afterwards.
 */
public final class OrderDesk {

    private final Map<Integer, CompletableFuture<String>> waiting = new HashMap<>();

    /** {@return the confirmation of a new order, for the caller to follow} */
    public CompletableFuture<String> open(int id) {
        synchronized (this) {
            return waiting.computeIfAbsent(id, key -> new CompletableFuture<>());
        }
    }

    /** The bug: whatever follows the future runs before the lock is released. */
    public void confirmInsideTheLock(int id) {
        synchronized (this) {
            CompletableFuture<String> confirmation = waiting.remove(id);
            if (confirmation != null) {
                confirmation.complete("confirmed");
            }
        }
    }

    /** The fix: the lock guards the map, and nothing else. */
    public void confirm(int id) {
        CompletableFuture<String> confirmation;
        synchronized (this) {
            confirmation = waiting.remove(id);
        }
        if (confirmation != null) {
            confirmation.complete("confirmed");
        }
    }
}
