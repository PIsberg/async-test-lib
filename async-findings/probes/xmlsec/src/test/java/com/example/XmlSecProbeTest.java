package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.StringReader;
import java.io.StringWriter;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.concurrent.atomic.AtomicInteger;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.apache.xml.security.Init;
import org.apache.xml.security.algorithms.MessageDigestAlgorithm;
import org.apache.xml.security.c14n.Canonicalizer;
import org.apache.xml.security.signature.XMLSignature;
import org.apache.xml.security.transforms.Transforms;
import org.apache.xml.security.utils.Constants;
import org.junit.jupiter.api.AfterEach;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;
import se.deversity.asynctest.AsyncTest;

/**
 * Library initialisation, signing and verification from every thread, each on its own document with
 * shared keys: a signed document verifies, and the same document with altered content is refused.
 */
class XmlSecProbeTest {
    static final KeyPair RSA;
    static {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            RSA = g.generateKeyPair();
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger refused = new AtomicInteger();
    final AtomicInteger forged = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " refused=" + refused + " forged=" + forged + " errors=" + errors);
        assertEquals(0, errors.get(), "an XML security call threw");
        assertEquals(0, refused.get(), "a correctly signed document did not verify");
        assertEquals(0, forged.get(), "an altered document verified");
    }

    static Document parse(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        return f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
    }

    static boolean verify(String xml) throws Exception {
        Document d = parse(xml);
        Element sig = (Element) d.getElementsByTagNameNS(Constants.SignatureSpecNS, "Signature").item(0);
        return new XMLSignature(sig, "").checkSignatureValue(RSA.getPublic());
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            Init.init();
            Document d = parse("<order xmlns:a=\"urn:a\"><a:user>user-" + n + "</a:user><amount>10</amount></order>");
            XMLSignature s = new XMLSignature(d, "", XMLSignature.ALGO_ID_SIGNATURE_RSA_SHA256, Canonicalizer.ALGO_ID_C14N_EXCL_OMIT_COMMENTS);
            d.getDocumentElement().appendChild(s.getElement());
            Transforms t = new Transforms(d);
            t.addTransform(Transforms.TRANSFORM_ENVELOPED_SIGNATURE);
            t.addTransform(Transforms.TRANSFORM_C14N_EXCL_OMIT_COMMENTS);
            s.addDocument("", t, MessageDigestAlgorithm.ALGO_ID_DIGEST_SHA256);
            s.sign(RSA.getPrivate());
            StringWriter w = new StringWriter();
            TransformerFactory.newInstance().newTransformer().transform(new DOMSource(d), new StreamResult(w));
            String signed = w.toString();
            if (!verify(signed)) refused.incrementAndGet();
            if (verify(signed.replace("<amount>10</amount>", "<amount>99</amount>"))) forged.incrementAndGet();
        } catch (Throwable e) {
            if (errors.incrementAndGet() < 4) e.printStackTrace(System.out);
        }
    }
}
