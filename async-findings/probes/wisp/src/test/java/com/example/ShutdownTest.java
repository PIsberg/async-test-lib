package com.example;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** Cancel a running job, shut down: the sequence with no assertion about the promise. */
class ShutdownTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void cancelThenShutdown() throws Exception {
        System.out.println("RESULT " + Shutdown.run(true));
    }
}
