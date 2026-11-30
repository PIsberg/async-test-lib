package com.example.agentfixture;

/**
 * Loops around {@link LateInheritedWaitBase#waitOnLateLock}, called under this class's name, and is
 * woven before its superclass (#1607). Never executed.
 */
public class LateInheritedWaitPool extends LateInheritedWaitBase {
    private boolean ready;

    /**
     * A guarded wait loop through the inherited helper.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void loopOnLateInheritedHelper() throws InterruptedException {
        synchronized (lateLock) {
            while (!ready) {
                waitOnLateLock(lateLock, 1);
            }
        }
    }
}
