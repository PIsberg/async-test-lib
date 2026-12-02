package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.crypto.tink.Aead;
import com.google.crypto.tink.KeysetHandle;
import com.google.crypto.tink.Mac;
import com.google.crypto.tink.PublicKeySign;
import com.google.crypto.tink.PublicKeyVerify;
import com.google.crypto.tink.RegistryConfiguration;
import com.google.crypto.tink.aead.AeadConfig;
import com.google.crypto.tink.aead.PredefinedAeadParameters;
import com.google.crypto.tink.mac.MacConfig;
import com.google.crypto.tink.mac.PredefinedMacParameters;
import com.google.crypto.tink.signature.PredefinedSignatureParameters;
import com.google.crypto.tink.signature.SignatureConfig;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Registration, key generation and shared primitives from every thread: own plaintext comes back,
 * wrong associated data, tags and signatures are refused, no nonce repeats.
 */
class TinkProbeTest {
    static final class Primitives {
        static final Aead GCM;
        static final Aead SIV;
        static final Aead XCHACHA;
        static final Mac MAC;
        static final PublicKeySign SIGN;
        static final PublicKeyVerify VERIFY;
        static {
            try {
                GCM = aead(PredefinedAeadParameters.AES256_GCM);
                SIV = aead(PredefinedAeadParameters.AES256_EAX);
                XCHACHA = aead(PredefinedAeadParameters.XCHACHA20_POLY1305);
                MAC = KeysetHandle.generateNew(PredefinedMacParameters.HMAC_SHA256_128BITTAG).getPrimitive(RegistryConfiguration.get(), Mac.class);
                KeysetHandle k = KeysetHandle.generateNew(PredefinedSignatureParameters.ECDSA_P256);
                SIGN = k.getPrimitive(RegistryConfiguration.get(), PublicKeySign.class);
                VERIFY = k.getPublicKeysetHandle().getPrimitive(RegistryConfiguration.get(), PublicKeyVerify.class);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        static Aead aead(com.google.crypto.tink.aead.AeadParameters p) throws GeneralSecurityException {
            return KeysetHandle.generateNew(p).getPrimitive(RegistryConfiguration.get(), Aead.class);
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger forged = new AtomicInteger();
    final AtomicInteger repeats = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Set<String> seen = ConcurrentHashMap.newKeySet();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " forged=" + forged + " nonceRepeats=" + repeats + " errors=" + errors);
        assertEquals(0, errors.get(), "a Tink call threw");
        assertEquals(0, wrong.get(), "own plaintext did not come back");
        assertEquals(0, forged.get(), "altered data was accepted");
        assertEquals(0, repeats.get(), "a nonce was used twice");
    }

    interface Check {
        void run() throws GeneralSecurityException;
    }

    void refused(Check c) {
        try {
            c.run();
            forged.incrementAndGet();
        } catch (GeneralSecurityException expected) {
            // refused, as it must be
        }
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            AeadConfig.register();
            MacConfig.register();
            SignatureConfig.register();
            byte[] plain = ("message-" + n).getBytes();
            byte[] ad = ("user-" + n).getBytes();
            for (Aead a : new Aead[] {Primitives.GCM, Primitives.SIV, Primitives.XCHACHA}) {
                byte[] c = a.encrypt(plain, ad);
                if (!Arrays.equals(plain, a.decrypt(c, ad))) wrong.incrementAndGet();
                // bytes 5..17 follow Tink's 5-byte key prefix and start the nonce
                if (!seen.add(a.getClass().getName() + System.identityHashCode(a) + HexFormat.of().formatHex(c, 5, 17))) repeats.incrementAndGet();
                refused(() -> a.decrypt(c, "other".getBytes()));
            }
            byte[] tag = Primitives.MAC.computeMac(plain);
            Primitives.MAC.verifyMac(tag, plain);
            refused(() -> Primitives.MAC.verifyMac(tag, ad));
            byte[] sig = Primitives.SIGN.sign(plain);
            Primitives.VERIFY.verify(sig, plain);
            refused(() -> Primitives.VERIFY.verify(sig, ad));
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
