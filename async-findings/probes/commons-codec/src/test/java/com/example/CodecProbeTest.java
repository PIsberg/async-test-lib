package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.codec.binary.Base32;
import org.apache.commons.codec.binary.Base64;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.codec.digest.Crypt;
import org.apache.commons.codec.digest.MurmurHash3;
import org.apache.commons.codec.language.DoubleMetaphone;
import org.apache.commons.codec.language.Soundex;
import org.apache.commons.codec.language.bm.BeiderMorseEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Shared encoder instances (Soundex, DoubleMetaphone, Base64, BeiderMorse rule caches): results equal a single-thread reference. */
class CodecProbeTest {
    static final String[] NAMES = {"Robert", "Rupert", "Tymczak", "Pfister", "Ashcraft", "Schwarzenegger", "Mueller", "Smith", "Smyth", "Catherine"};
    final Soundex soundex = new Soundex();
    final DoubleMetaphone dm = new DoubleMetaphone();
    final Base64 b64 = new Base64();
    final BeiderMorseEncoder bm = new BeiderMorseEncoder();
    final String[] wantSx = new String[NAMES.length], wantDm = new String[NAMES.length], wantBm = new String[NAMES.length], wantCrypt = new String[NAMES.length];
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        for (int i = 0; i < NAMES.length; i++) {
            wantSx[i] = soundex.encode(NAMES[i]);
            wantDm[i] = dm.encode(NAMES[i]);
            wantBm[i] = new BeiderMorseEncoder().encode(NAMES[i]);
            wantCrypt[i] = Crypt.crypt(NAMES[i], "$6$saltsalt$");
        }
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "an encode threw");
        assertEquals(0, wrong.get(), "a result differed from the reference");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            int i = n % NAMES.length;
            if (!wantSx[i].equals(soundex.encode(NAMES[i]))) wrong.incrementAndGet();
            if (!wantDm[i].equals(dm.encode(NAMES[i]))) wrong.incrementAndGet();
            if (!wantBm[i].equals(bm.encode(NAMES[i]))) wrong.incrementAndGet();
            if (!wantCrypt[i].equals(Crypt.crypt(NAMES[i], "$6$saltsalt$"))) wrong.incrementAndGet();
            byte[] raw = (NAMES[i] + n).getBytes();
            if (!new String(b64.decode(b64.encode(raw))).equals(NAMES[i] + n)) wrong.incrementAndGet();
            if (!new String(new Base32().decode(new Base32().encode(raw))).equals(NAMES[i] + n)) wrong.incrementAndGet();
            if (!new String(Hex.decodeHex(Hex.encodeHexString(raw))).equals(NAMES[i] + n)) wrong.incrementAndGet();
            if (!DigestUtils.sha256Hex(raw).equals(DigestUtils.sha256Hex(raw))) wrong.incrementAndGet();
            if (MurmurHash3.hash32x86(raw) != MurmurHash3.hash32x86(raw.clone())) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
