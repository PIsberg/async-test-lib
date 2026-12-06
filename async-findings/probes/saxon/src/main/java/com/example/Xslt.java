package com.example;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.xml.transform.stream.StreamSource;
import net.sf.saxon.s9api.*;

/** One Processor, one compiled XsltExecutable and one compiled XPathExecutable shared; each thread transforms its own document. Output must contain that thread's id. */
public final class Xslt {
    static final String XSL = "<xsl:stylesheet version='3.0' xmlns:xsl='http://www.w3.org/1999/XSL/Transform' xmlns:xs='http://www.w3.org/2001/XMLSchema'>"
        + "<xsl:output method='text'/><xsl:key name='k' match='i' use='@n'/><xsl:param name='p' select=\"'none'\"/>"
        + "<xsl:function name='f:sq' xmlns:f='urn:f'><xsl:param name='x' as='xs:integer'/><xsl:sequence select='$x * $x'/></xsl:function>"
        + "<xsl:template match='/r'>id=<xsl:value-of select='@id'/>;p=<xsl:value-of select='$p'/>;sum=<xsl:value-of select='sum(i/@n ! xs:integer(.))'/>;sq=<xsl:value-of select=\"f:sq(xs:integer(@id))\" xmlns:f='urn:f'/>;key=<xsl:value-of select=\"count(key('k','3'))\"/>;gen=<xsl:value-of select='generate-id(i[1]) != \"\"'/></xsl:template></xsl:stylesheet>";

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 3000);
        var proc = new Processor(false);
        var xslt = proc.newXsltCompiler().compile(new StreamSource(new StringReader(XSL)));
        var xp = proc.newXPathCompiler().compile("sum(//i/@n ! xs:integer(.))"); // xs prefix is predeclared
        var ok = new LongAdder(); var bad = new LongAdder(); var xpBad = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        int n = id * 100000 + i;
                        var doc = "<r id='" + id + "'><i n='1'/><i n='2'/><i n='3'/><i n='" + (i % 50) + "'/></r>";
                        var sw = new StringWriter();
                        var tr = xslt.load30(); tr.setStylesheetParameters(Map.of(new QName("p"), new XdmAtomicValue("t" + n)));
                        var ser = proc.newSerializer(sw);
                        tr.transform(new StreamSource(new StringReader(doc)), ser);
                        int sum = 6 + (i % 50);
                        var exp = "id=" + id + ";p=t" + n + ";sum=" + sum + ";sq=" + (long) id * id + ";key=" + (1 + (i % 50 == 3 ? 1 : 0)) + ";gen=true";
                        if (sw.toString().equals(exp)) ok.increment(); else { bad.increment(); if (bad.sum() < 3) System.out.println("MISMATCH got " + sw + " expected " + exp); }
                        var xe = xp.load(); xe.setContextItem(proc.newDocumentBuilder().build(new StreamSource(new StringReader(doc))));
                        if (((XdmAtomicValue) xe.evaluateSingle()).getLongValue() != sum) xpBad.increment();
                    }
                } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\n")[0], k -> new LongAdder()).increment(); }
                finally { done.countDown(); }
            });
        }
        done.await(240, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + per + ": xslt right " + ok + ", wrong " + bad + "; xpath wrong " + xpBad + "; errors " + err);
        System.exit(0);
    }
}
