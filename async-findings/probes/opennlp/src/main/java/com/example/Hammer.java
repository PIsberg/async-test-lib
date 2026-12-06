package com.example;

import java.io.InputStream;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import opennlp.tools.langdetect.*;
import opennlp.tools.lemmatizer.*;
import opennlp.tools.postag.*;
import opennlp.tools.sentdetect.*;
import opennlp.tools.stemmer.*;
import opennlp.tools.tokenize.*;

/** Agent-free harness: shared instances of the 3.0.0 thread-safe ME classes, answers compared with a single-thread reference. */
public final class Hammer {
  static InputStream res(String n) { return Hammer.class.getClassLoader().getResourceAsStream(n); }
  static final String[] TEXTS = {
    "Mr. Smith went to Washington. He saw the Capitol! Did he like it? Dr. Jones said no.",
    "The quick brown fox jumps over the lazy dog. It was not amused. Prof. Higgins laughed at 3 p.m. yesterday.",
    "Stress tests find races. They do so by forcing threads to collide. Some collisions are harmless; others are not.",
    "U.S. markets rose on Tuesday. Analysts, however, were cautious: rates may move again. See www.example.com for details.",
    "She asked, \"Where are you going?\" He did not answer. The door closed behind him."};

  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 16), iters = Integer.getInteger("iters", 2000);
    String which = System.getProperty("which", "all");
    SentenceModel sm = new SentenceModel(res("opennlp-en-ud-ewt-sentence-1.3-2.5.4.bin"));
    TokenizerModel tm = new TokenizerModel(res("opennlp-en-ud-ewt-tokens-1.3-2.5.4.bin"));
    POSModel pm = new POSModel(res("opennlp-en-ud-ewt-pos-1.3-2.5.4.bin"));
    LemmatizerModel lm = new LemmatizerModel(res("opennlp-en-ud-ewt-lemmas-1.3-2.5.4.bin"));
    LanguageDetectorModel dm = new LanguageDetectorModel(res("langdetect-183.bin"));
    int rounds = Integer.getInteger("rounds", 1);
    boolean fresh = Boolean.getBoolean("fresh");
    for (int r = 0; r < rounds; r++) {
    var sd = new SentenceDetectorME(sm); var tk = new TokenizerME(tm);
    var pos = new POSTaggerME(pm, POSTagFormat.CUSTOM); var lem = new LemmatizerME(lm); var ld = new LanguageDetectorME(dm);
    var rsd = fresh ? new SentenceDetectorME(sm) : sd; var rtk = fresh ? new TokenizerME(tm) : tk;
    var rpos = fresh ? new POSTaggerME(pm, POSTagFormat.CUSTOM) : pos; var rlem = fresh ? new LemmatizerME(lm) : lem; var rld = fresh ? new LanguageDetectorME(dm) : ld;
    int n = TEXTS.length;
    String[][] refSent = new String[n][], refTok = new String[n][], refTag = new String[n][], refLem = new String[n][];
    double[][] refSentP = new double[n][], refTokP = new double[n][], refTagP = new double[n][];
    String[] refLang = new String[n];
    for (int i = 0; i < n; i++) {
      refSent[i] = rsd.sentDetect(TEXTS[i]); refSentP[i] = rsd.probs();
      refTok[i] = rtk.tokenize(TEXTS[i]); refTokP[i] = rtk.probs();
      refTag[i] = rpos.tag(refTok[i]); refTagP[i] = rpos.probs();
      refLem[i] = rlem.lemmatize(refTok[i], refTag[i]);
      refLang[i] = rld.predictLanguage(TEXTS[i]).getLang();
    }
    Map<String, AtomicInteger> bad = new ConcurrentHashMap<>();
    Map<String, String> sample = new ConcurrentHashMap<>();
    AtomicInteger total = new AtomicInteger();
    CyclicBarrier go = new CyclicBarrier(threads);
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) {
      final int tt = t;
      fs.add(ex.submit(() -> {
        go.await();
        for (int k = 0; k < iters; k++) {
          int i = (k + tt) % n;
          try {
            if (!which.equals("all") && !which.contains("sent") ) {} else {
              String[] s = sd.sentDetect(TEXTS[i]); double[] p = sd.probs();
              chk(bad, sample, "sent", Arrays.equals(s, refSent[i]) && Arrays.equals(p, refSentP[i]), TEXTS[i]);
            }
            if (which.equals("all") || which.contains("tok")) {
              String[] s = tk.tokenize(TEXTS[i]); double[] p = tk.probs();
              chk(bad, sample, "tok", Arrays.equals(s, refTok[i]) && Arrays.equals(p, refTokP[i]), TEXTS[i]);
            }
            if (which.equals("all") || which.contains("pos")) {
              String[] g = pos.tag(refTok[i]); double[] p = pos.probs();
              chk(bad, sample, "pos", Arrays.equals(g, refTag[i]) && Arrays.equals(p, refTagP[i]), TEXTS[i]);
            }
            if (which.equals("all") || which.contains("lem")) {
              String[] l = lem.lemmatize(refTok[i], refTag[i]);
              chk(bad, sample, "lem", Arrays.equals(l, refLem[i]), TEXTS[i]);
            }
            if (which.equals("all") || which.contains("lang")) {
              chk(bad, sample, "lang", ld.predictLanguage(TEXTS[i]).getLang().equals(refLang[i]), TEXTS[i]);
            }
            if (which.contains("clear") && k % 50 == 0) { pos.clearThreadLocalState(); sd.clearThreadLocalState(); tk.clearThreadLocalState(); }
            total.incrementAndGet();
          } catch (Throwable e) {
            bad.computeIfAbsent("EXC " + e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet();
            sample.putIfAbsent("EXC " + e.getClass().getSimpleName(), String.valueOf(e) + " " + Arrays.toString(e.getStackTrace()).substring(0, 400));
          }
        }
        return null;
      }));
    }
    for (var f : fs) f.get();
    ex.shutdown();
    System.out.println("round=" + r + " iterations=" + total + " mismatches=" + bad);
    sample.forEach((k, v) -> System.out.println("  " + k + ": " + v));
    }
  }
  static void chk(Map<String, AtomicInteger> bad, Map<String, String> sample, String k, boolean ok, String ctx) {
    if (!ok) { bad.computeIfAbsent(k, x -> new AtomicInteger()).incrementAndGet(); sample.putIfAbsent(k, ctx); }
  }
}
