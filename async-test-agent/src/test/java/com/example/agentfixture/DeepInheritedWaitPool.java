package com.example.agentfixture;

/**
 * Loops around a helper declared two levels up, which waits through a private method of that class
 * (#1607). Never executed.
 */
public class DeepInheritedWaitPool extends DeepInheritedWaitMiddle {
    private boolean ready;

    /**
     * A guarded wait loop through the grandparent's helper.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    void loopOnDeepInheritedHelper() throws InterruptedException {
        synchronized (deepLock) {
            while (!ready) {
                waitOnDeepLock(deepLock, 1);
            }
        }
    }
}
