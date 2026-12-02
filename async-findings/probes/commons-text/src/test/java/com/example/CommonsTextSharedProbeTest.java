package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.text.StringEscapeUtils;
import org.apache.commons.text.StringSubstitutor;
import org.apache.commons.text.similarity.FuzzyScore;
import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.apache.commons.text.similarity.LevenshteinDistance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Shared StringSubstitutor and similarity objects: results equal a single-thread reference. */
class CommonsTextSharedProbeTest {
    StringSubstitutor sub;
    LevenshteinDistance lev;
    JaroWinklerSimilarity jw;
    FuzzyScore fuzzy;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final String[] words = {"kitten", "sitting", "saturday", "sunday", "concurrent", "concurrency", "thread", "threading"};
    final int[][] wantLev = new int[words.length][words.length];
    final double[][] wantJw = new double[words.length][words.length];
    final int[][] wantFuzzy = new int[words.length][words.length];

    @BeforeEach
    void setUp() {
        sub = new StringSubstitutor(Map.of("name", "world", "n", "7"));
        lev = LevenshteinDistance.getDefaultInstance();
        jw = new JaroWinklerSimilarity();
        fuzzy = new FuzzyScore(java.util.Locale.ENGLISH);
        for (int i = 0; i < words.length; i++)
            for (int j = 0; j < words.length; j++) {
                wantLev[i][j] = lev.apply(words[i], words[j]);
                wantJw[i][j] = jw.apply(words[i], words[j]);
                wantFuzzy[i][j] = fuzzy.fuzzyScore(words[i], words[j]);
            }
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a call threw");
        assertEquals(0, wrong.get(), "a result differed from the reference");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            if (!"hello world 7 dflt".equals(sub.replace("hello ${name} ${n} ${missing:-dflt}"))) wrong.incrementAndGet();
            if (!"aGk=".equals(StringSubstitutor.createInterpolator().replace("${base64Encoder:hi}"))) wrong.incrementAndGet();
            int i = n % words.length, j = (n / 3) % words.length;
            if (lev.apply(words[i], words[j]) != wantLev[i][j]) wrong.incrementAndGet();
            if (jw.apply(words[i], words[j]) != wantJw[i][j]) wrong.incrementAndGet();
            if (fuzzy.fuzzyScore(words[i], words[j]) != wantFuzzy[i][j]) wrong.incrementAndGet();
            if (!"a &lt; b &amp;&amp; b".equals(StringEscapeUtils.escapeHtml4("a < b && b"))) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
