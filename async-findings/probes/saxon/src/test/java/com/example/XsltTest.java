package com.example;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.*;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers run one shared compiled stylesheet over their own documents; output compared with the expected text. */
class XsltTest {
    static final Processor proc = new Processor(false);
    static final XsltExecutable xslt;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
    static {
        try { xslt = proc.newXsltCompiler().compile(new StreamSource(new StringReader(
            "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform'><xsl:output method='text'/><xsl:param name='p' select=\"'none'\"/>"
            + "<xsl:template match='/r'>id=<xsl:value-of select='@id'/>;p=<xsl:value-of select='$p'/>;n=<xsl:value-of select='count(i)'/></xsl:template></xsl:stylesheet>"))); }
        catch (SaxonApiException e) { throw new ExceptionInInitializerError(e); }
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void transform() {
        int n = seq.getAndIncrement();
        try {
            var sw = new StringWriter(); var tr = xslt.load30();
            tr.setStylesheetParameters(Map.of(new QName("p"), new XdmAtomicValue("t" + n)));
            tr.transform(new StreamSource(new StringReader("<r id='" + n + "'><i/><i/></r>")), proc.newSerializer(sw));
            if (sw.toString().equals("id=" + n + ";p=t" + n + ";n=2")) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() { System.out.println("RESULT ok=" + ok + " wrong=" + wrong + " failed=" + failed); }
}
