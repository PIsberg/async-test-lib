package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;
import org.HdrHistogram.WriterReaderPhaser;
import org.junit.jupiter.api.Test;

class InterruptFlagFlipPhaseProbeTest {
    @Test
    void flipPhaseRestoresInterruptStatus() throws Exception {
        WriterReaderPhaser phaser = new WriterReaderPhaser();
        long critical = phaser.writerCriticalSectionEnter();
        Thread releaser = new Thread(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            phaser.writerCriticalSectionExit(critical);
        });
        releaser.start();
        phaser.readerLock();
        try {
            Thread.currentThread().interrupt();
            phaser.flipPhase(10_000_000L);
            assertTrue(Thread.currentThread().isInterrupted(), "flipPhase swallowed the interrupt");
        } finally {
            Thread.interrupted();
            phaser.readerUnlock();
        }
        releaser.join();
    }
}
