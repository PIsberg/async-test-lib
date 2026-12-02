package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Security;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyAgreement;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.math.ec.ECPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Shared curve parameters (lazily precomputed multiplier tables), shared keys: every result must equal a single-thread reference. */
class BouncyCastleSharedCurveProbeTest {
    X9ECParameters params;
    KeyPair a, b;
    byte[] wantSecret;
    final BigInteger[] ks = new BigInteger[8];
    final byte[][] wantPoints = new byte[8][];
    byte[] wantDigest;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        Security.addProvider(new BouncyCastleProvider());
        // a fresh curve object, so its precomputation is built under the race, plus a reference from a second copy built here
        params = CustomNamedCurves.getByName("secp256r1");
        X9ECParameters ref = org.bouncycastle.asn1.nist.NISTNamedCurves.getByName("P-256");
        for (int i = 0; i < ks.length; i++) {
            ks[i] = BigInteger.valueOf(0x1234567L * (i + 3)).multiply(BigInteger.TWO.pow(200 + i)).add(BigInteger.valueOf(i + 11));
            wantPoints[i] = ref.getG().multiply(ks[i]).normalize().getEncoded(false);
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC", "BC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        a = g.generateKeyPair();
        b = g.generateKeyPair();
        wantSecret = agree(a, b);
        wantDigest = MessageDigest.getInstance("SHA-256", "BC").digest("probe".getBytes());
    }

    static byte[] agree(KeyPair mine, KeyPair theirs) throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH", "BC");
        ka.init(mine.getPrivate());
        ka.doPhase(theirs.getPublic(), true);
        return ka.generateSecret();
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a crypto operation threw");
        assertEquals(0, wrong.get(), "a result differed from the single-thread reference");
    }

    @AsyncTest(threads = 6, invocations = 50, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            int i = n % ks.length;
            ECPoint p = params.getG().multiply(ks[i]).normalize();
            if (!java.util.Arrays.equals(p.getEncoded(false), wantPoints[i])) wrong.incrementAndGet();
            if (!java.util.Arrays.equals(agree(a, b), wantSecret)) wrong.incrementAndGet();
            if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256", "BC").digest("probe".getBytes()), wantDigest)) wrong.incrementAndGet();
            Signature s = Signature.getInstance("SHA256withECDSA", "BC");
            s.initSign(a.getPrivate());
            byte[] msg = ("m" + n).getBytes();
            s.update(msg);
            byte[] sig = s.sign();
            Signature v = Signature.getInstance("SHA256withECDSA", "BC");
            v.initVerify(a.getPublic());
            v.update(msg);
            if (!v.verify(sig)) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
