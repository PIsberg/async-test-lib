package com.example;

import java.io.InputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import opennlp.tools.postag.*;
import opennlp.tools.sentdetect.*;
import opennlp.tools.tokenize.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers share one SentenceDetectorME, TokenizerME and POSTaggerME (documented thread-safe since 3.0.0). */
class NlpTest {
  static SentenceDetectorME sd; static TokenizerME tk; static POSTaggerME pos;
  static String[][] refSent, refTok, refTag; static double[][] refSentP, refTagP;
  static final AtomicInteger seq = new AtomicInteger(), ok = new AtomicInteger(), wrong = new AtomicInteger();

  static InputStream res(String n) { return NlpTest.class.getClassLoader().getResourceAsStream(n); }

  @BeforeAll
  static void load() throws Exception {
    var s = new SentenceModel(res("opennlp-en-ud-ewt-sentence-1.3-2.5.4.bin"));
    var t = new TokenizerModel(res("opennlp-en-ud-ewt-tokens-1.3-2.5.4.bin"));
    var p = new POSModel(res("opennlp-en-ud-ewt-pos-1.3-2.5.4.bin"));
    var rs = new SentenceDetectorME(s); var rt = new TokenizerME(t); var rp = new POSTaggerME(p, POSTagFormat.CUSTOM);
    int n = Hammer.TEXTS.length;
    refSent = new String[n][]; refTok = new String[n][]; refTag = new String[n][]; refSentP = new double[n][]; refTagP = new double[n][];
    for (int i = 0; i < n; i++) {
      refSent[i] = rs.sentDetect(Hammer.TEXTS[i]); refSentP[i] = rs.probs();
      refTok[i] = rt.tokenize(Hammer.TEXTS[i]); refTag[i] = rp.tag(refTok[i]); refTagP[i] = rp.probs();
    }
    sd = new SentenceDetectorME(s); tk = new TokenizerME(t); pos = new POSTaggerME(p, POSTagFormat.CUSTOM);
  }

  @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void shared() {
    int i = seq.getAndIncrement() % Hammer.TEXTS.length; String text = Hammer.TEXTS[i];
    boolean good = Arrays.equals(sd.sentDetect(text), refSent[i]) && Arrays.equals(sd.probs(), refSentP[i])
        && Arrays.equals(tk.tokenize(text), refTok[i])
        && Arrays.equals(pos.tag(refTok[i]), refTag[i]) && Arrays.equals(pos.probs(), refTagP[i]);
    if (good) ok.incrementAndGet(); else wrong.incrementAndGet();
  }

  @AfterAll
  static void report() { System.out.println("RESULT right=" + ok + " wrong=" + wrong); }
}
