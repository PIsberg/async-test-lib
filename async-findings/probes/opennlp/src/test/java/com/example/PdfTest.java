package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers load, extract and render the same PDFs (shared FontMapper, font cache and CMap cache). */
class PdfTest {
  static byte[][] pdfs = new byte[6][]; static String[] want = new String[6];
  static final AtomicInteger seq = new AtomicInteger(), ok = new AtomicInteger(), wrong = new AtomicInteger();

  @BeforeAll
  static void make() throws Exception { for (int i = 0; i < 6; i++) { pdfs[i] = PdfHammer.make(i); want[i] = PdfHammer.work(pdfs[i], true); } }

  @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void loadExtractRender() throws Exception {
    int i = seq.getAndIncrement() % 6;
    if (PdfHammer.work(pdfs[i], true).equals(want[i])) ok.incrementAndGet(); else wrong.incrementAndGet();
  }

  @AfterAll
  static void report() { System.out.println("RESULT right=" + ok + " wrong=" + wrong); }
}
