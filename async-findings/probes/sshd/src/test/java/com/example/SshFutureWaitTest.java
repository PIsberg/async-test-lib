package com.example;

import org.apache.sshd.client.future.DefaultAuthFuture;
import se.deversity.asynctest.AsyncTest;

/** One SSHD future per body, completed by another thread while the body waits for it: nothing else. */
class SshFutureWaitTest {
    @AsyncTest(threads = 6, invocations = 20, detectAll = true)
    void body() throws Exception {
        DefaultAuthFuture f = new DefaultAuthFuture("x", null);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            f.setAuthed(true);
        });
        t.start();
        f.verify(5_000);
    }
}
