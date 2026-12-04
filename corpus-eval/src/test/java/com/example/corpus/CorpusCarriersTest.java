package com.example.corpus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Keeps every corpus fork on a virtual-thread scheduler with more carriers than a row has threads.
 *
 * <p>Several rows spin in {@code Thread.onSpinWait()} until a peer publishes, and a row runs on
 * virtual threads unless it says otherwise. A spinning virtual thread never leaves its carrier, so
 * with the default of one carrier per core a runner with fewer cores than {@code THREADS} can give
 * every carrier to the readers and none to the writer. The round times out, the abandoned readers
 * keep spinning, and every later virtual-thread row in the fork times out with them: 86 of 253
 * idiom rows on the Java 21 leg of one pull request that changed no code.
 */
class CorpusCarriersTest {

    private static final Path POM = Path.of("pom.xml").toAbsolutePath();

    @Test
    @DisplayName("every corpus fork gets more virtual-thread carriers than a row has threads")
    void everyForkHasASpareCarrier() throws IOException {
        String pom = Files.readString(POM, StandardCharsets.UTF_8).replaceAll("(?s)<!--.*?-->", "");

        Matcher carriers = Pattern.compile("<corpus\\.carriers>(\\d+)</corpus\\.carriers>").matcher(pom);
        assertTrue(carriers.find(), "corpus-eval/pom.xml declares no corpus.carriers property");
        int rowThreads = Math.max(CorpusIdiomLaneTest.THREADS, Math.max(CorpusAgentPairLaneTest.THREADS,
                Math.max(CorpusRecordingLaneTest.THREADS, CorpusEvalTest.THREADS)));
        assertTrue(Integer.parseInt(carriers.group(1)) > rowThreads,
                "corpus.carriers must exceed the " + rowThreads + " threads of a row");

        Matcher argLines = Pattern.compile("<argLine>(.*?)</argLine>").matcher(pom);
        int seen = 0;
        while (argLines.find()) {
            seen++;
            assertTrue(argLines.group(1).contains("-Djdk.virtualThreadScheduler.parallelism=${corpus.carriers}"),
                    "this argLine leaves the fork at one carrier per core: " + argLines.group(1));
        }
        assertTrue(seen > 0, "corpus-eval/pom.xml has no argLine to check");
    }
}
