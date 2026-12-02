package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.ibm.icu.text.Collator;
import com.ibm.icu.text.MessageFormat;
import com.ibm.icu.text.NumberFormat;
import com.ibm.icu.text.Normalizer2;
import com.ibm.icu.text.Transliterator;
import com.ibm.icu.util.ULocale;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** ICU4J lazily loads resource bundles and builds factories on first use: results from 6 threads must equal a single-thread reference. */
class Icu4jSharedProbeTest {
    static final String[] LOCALES = {"en_US", "sv_SE", "de_DE", "ja_JP", "ar_EG", "hi_IN", "tr_TR", "th_TH"};
    static final String TRANS_IN = "" + (char) 0x416 + (char) 0x443 + (char) 0x43a + " " + (char) 0x6771 + (char) 0x4eac + " caf" + (char) 233;
    static final String NFC_IN = "e" + (char) 0x301 + "a" + (char) 0x30a;
    final String[] wantNumber = new String[LOCALES.length];
    final String[] wantSorted = new String[LOCALES.length];
    final String[] wantMsg = new String[LOCALES.length];
    String wantTranslit;
    String wantNfc;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    static String sorted(int i) {
        String[] words = {"zebra", "apple", "Zulu", "angstrom", "abc", "ABC", "caf" + (char) 233, "cafe", "n" + (char) 0xf6 + "t", "not"};
        Arrays.sort(words, Collator.getInstance(new ULocale(LOCALES[i])));
        return String.join(",", words);
    }

    static String msg(int i) {
        return new MessageFormat("{0,plural,one{# item}other{# items}} for {1,number,integer}", new ULocale(LOCALES[i])).format(new Object[] {i + 1, 1234567L * (i + 1)});
    }

    @BeforeEach
    void setUp() {
        for (int i = 0; i < LOCALES.length; i++) {
            wantNumber[i] = NumberFormat.getInstance(new ULocale(LOCALES[i])).format(1234567.891 + i);
            wantSorted[i] = sorted(i);
            wantMsg[i] = msg(i);
        }
        wantTranslit = Transliterator.getInstance("Any-Latin; Latin-ASCII").transliterate(TRANS_IN);
        wantNfc = Normalizer2.getNFCInstance().normalize(NFC_IN);
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "an ICU call threw");
        assertEquals(0, wrong.get(), "a result differed from the single-thread reference");
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            int i = n % LOCALES.length;
            if (!wantNumber[i].equals(NumberFormat.getInstance(new ULocale(LOCALES[i])).format(1234567.891 + i))) wrong.incrementAndGet();
            if (!wantSorted[i].equals(sorted(i))) wrong.incrementAndGet();
            if (!wantMsg[i].equals(msg(i))) wrong.incrementAndGet();
            if (!wantTranslit.equals(Transliterator.getInstance("Any-Latin; Latin-ASCII").transliterate(TRANS_IN))) wrong.incrementAndGet();
            if (!wantNfc.equals(Normalizer2.getNFCInstance().normalize(NFC_IN))) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
