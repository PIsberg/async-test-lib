package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.*;
import com.nimbusds.jose.jwk.source.*;
import com.nimbusds.jose.proc.*;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.*;
import com.nimbusds.jwt.proc.*;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Shared signers, verifiers, encrypter, decrypter and JWT processor: every token verifies and
 * carries its own claims, a token with another token's signature is refused, no GCM IV repeats.
 */
class NimbusProbeTest {
    static final RSAKey RSA;
    static final ECKey EC;
    static final byte[] HMAC = new byte[64];
    static final SecretKey AES;
    static final JWSSigner RS, ES, HS;
    static final JWSVerifier RV, EV, HV;
    static final JWEEncrypter ENC;
    static final JWEDecrypter DEC;
    static final ConfigurableJWTProcessor<SecurityContext> PROC = new DefaultJWTProcessor<>();
    static {
        try {
            RSA = new RSAKeyGenerator(2048).keyID("r1").generate();
            EC = new ECKeyGenerator(Curve.P_256).keyID("e1").generate();
            new java.security.SecureRandom().nextBytes(HMAC);
            KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(256);
            AES = kg.generateKey();
            RS = new RSASSASigner(RSA);
            ES = new ECDSASigner(EC);
            HS = new MACSigner(HMAC);
            RV = new RSASSAVerifier(RSA.toPublicJWK());
            EV = new ECDSAVerifier(EC.toPublicJWK());
            HV = new MACVerifier(HMAC);
            ENC = new DirectEncrypter(AES);
            DEC = new DirectDecrypter(AES);
            JWKSource<SecurityContext> src = new ImmutableJWKSet<>(new JWKSet(java.util.List.of(RSA.toPublicJWK(), EC.toPublicJWK())));
            PROC.setJWSKeySelector(new JWSVerificationKeySelector<>(Set.of(JWSAlgorithm.RS256, JWSAlgorithm.ES256), src));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger forged = new AtomicInteger();
    final AtomicInteger ivRepeats = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Set<String> ivs = ConcurrentHashMap.newKeySet();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " forged=" + forged + " ivRepeats=" + ivRepeats + " ivs=" + ivs.size() + " errors=" + errors);
        assertEquals(0, errors.get(), "a JOSE call threw");
        assertEquals(0, wrong.get(), "a valid token failed to verify, decrypt or carry its own claims");
        assertEquals(0, forged.get(), "a token with another token's signature was accepted");
        assertEquals(0, ivRepeats.get(), "a GCM IV was used twice");
    }

    static SignedJWT sign(JWSAlgorithm alg, JWSSigner s, String kid, String sub) throws Exception {
        SignedJWT t = new SignedJWT(new JWSHeader.Builder(alg).keyID(kid).build(), new JWTClaimsSet.Builder().subject(sub).build());
        t.sign(s);
        return t;
    }

    void signed(JWSAlgorithm alg, JWSSigner s, JWSVerifier v, String kid, String sub, boolean processor) throws Exception {
        String a = sign(alg, s, kid, sub).serialize();
        String b = sign(alg, s, kid, sub + "-other").serialize();
        SignedJWT pa = SignedJWT.parse(a);
        if (!pa.verify(v) || !sub.equals(pa.getJWTClaimsSet().getSubject())) wrong.incrementAndGet();
        if (processor && !sub.equals(PROC.process(a, null).getSubject())) wrong.incrementAndGet();
        String swapped = a.substring(0, a.lastIndexOf('.')) + b.substring(b.lastIndexOf('.'));
        if (SignedJWT.parse(swapped).verify(v)) forged.incrementAndGet();
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        String sub = "user-" + n;
        try {
            signed(JWSAlgorithm.RS256, RS, RV, "r1", sub, true);
            signed(JWSAlgorithm.ES256, ES, EV, "e1", sub, true);
            signed(JWSAlgorithm.HS512, HS, HV, "h1", sub, false);
            EncryptedJWT e = new EncryptedJWT(new JWEHeader(JWEAlgorithm.DIR, EncryptionMethod.A256GCM), new JWTClaimsSet.Builder().subject(sub).build());
            e.encrypt(ENC);
            String w = e.serialize();
            Base64URL iv = EncryptedJWT.parse(w).getIV();
            if (!ivs.add(iv.toString())) ivRepeats.incrementAndGet();
            EncryptedJWT d = EncryptedJWT.parse(w);
            d.decrypt(DEC);
            if (!sub.equals(d.getJWTClaimsSet().getSubject())) wrong.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
