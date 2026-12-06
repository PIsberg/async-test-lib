package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import opennlp.tools.namefind.*;
import opennlp.tools.stemmer.*;
import opennlp.tools.stemmer.snowball.*;
import opennlp.tools.util.*;
import opennlp.tools.util.featuregen.*;

/** Agent-free: shared stemmers and a shared NameFinderME (tiny model trained in-process), answers compared with a reference. */
public final class HammerMore {
  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 16), iters = Integer.getInteger("iters", 20000);
    String[] words = {"running", "flies", "happily", "caresses", "ponies", "agreed", "plastered", "motoring", "sing", "conflated", "troubled", "sized", "hopping", "tanned", "falling", "hissing", "fizzed", "failing", "filing", "relational", "conditional", "rational", "valenci", "digitizer"};
    StemmerFactory porter = new PorterStemmerFactory();
    Stemmer ref = porter.newStemmer();
    String[] want = new String[words.length];
    for (int i = 0; i < words.length; i++) want[i] = ref.stem(words[i]).toString();
    var caching = new CachingStemmer(porter, 8);
    var sharing = new SharingStemmer(porter);
    var snow = new SnowballStemmer(SnowballStemmer.ALGORITHM.ENGLISH);
    String[] snowWant = new String[words.length];
    for (int i = 0; i < words.length; i++) snowWant[i] = new SnowballStemmer(SnowballStemmer.ALGORITHM.ENGLISH).stem(words[i]).toString();

    // tiny NER model
    List<NameSample> samples = new ArrayList<>();
    String[][] sents = {{"Alice","met","Bob","in","Paris","."},{"Carol","and","Dave","left","Rome","."},{"Erin","saw","Frank","at","Oslo","."},{"Grace","called","Heidi","from","Lima","."}};
    for (int r = 0; r < 20; r++) for (String[] s : sents) samples.add(new NameSample(s, new Span[]{new Span(0,1,"person"), new Span(s[2].equals("Bob")||s[2].equals("Dave")||s[2].equals("Frank")||s[2].equals("Heidi")?2:2,3,"person"), new Span(4,5,"place")}, true));
    var params = new TrainingParameters(); params.put(TrainingParameters.ITERATIONS_PARAM, 50); params.put(TrainingParameters.CUTOFF_PARAM, 0);
    TokenNameFinderModel m = NameFinderME.train("en", null, ObjectStreamUtils.createObjectStream(samples), params, new TokenNameFinderFactory());
    var refNf = new NameFinderME(m);
    var nf = new NameFinderME(m);
    String[][] docs = {sents[0], sents[1], {"Ivan","met","Judy","in","Kyiv","."}, {"Mallory","left","Oslo","."}};
    Span[][] nfWant = new Span[docs.length][];
    for (int i = 0; i < docs.length; i++) { refNf.clearAdaptiveData(); nfWant[i] = refNf.find(docs[i]); }

    Map<String, AtomicInteger> bad = new ConcurrentHashMap<>(); Map<String,String> sample = new ConcurrentHashMap<>();
    CyclicBarrier go = new CyclicBarrier(threads); ExecutorService ex = Executors.newFixedThreadPool(threads); List<Future<?>> fs = new ArrayList<>();
    for (int t = 0; t < threads; t++) { final int tt = t; fs.add(ex.submit(() -> {
      go.await();
      for (int k = 0; k < iters; k++) {
        int i = (k + tt) % words.length;
        try {
          Hammer.chk(bad, sample, "caching", caching.stem(words[i]).toString().equals(want[i]), words[i] + "->" + caching.stem(words[i]) + " want " + want[i]);
          Hammer.chk(bad, sample, "sharing", sharing.stem(words[i]).toString().equals(want[i]), words[i]);
          Hammer.chk(bad, sample, "snowball", snow.stem(words[i]).toString().equals(snowWant[i]), words[i] + "->" + snow.stem(words[i]) + " want " + snowWant[i]);
          if (k % 20 == 0) {
            int d = (k / 20 + tt) % docs.length; nf.clearAdaptiveData();
            Hammer.chk(bad, sample, "namefind", Arrays.equals(nf.find(docs[d]), nfWant[d]), Arrays.toString(docs[d]));
            double[] p = nf.probs(); Hammer.chk(bad, sample, "nfprobs", p.length == docs[d].length, "len");
          }
        } catch (Throwable e) { bad.computeIfAbsent("EXC " + e.getClass().getSimpleName(), x -> new AtomicInteger()).incrementAndGet(); sample.putIfAbsent("EXC " + e.getClass().getSimpleName(), String.valueOf(e)); }
      }
      return null; })); }
    for (var f : fs) f.get(); ex.shutdown();
    System.out.println("mismatches=" + bad); sample.forEach((k, v) -> System.out.println("  " + k + ": " + v));
  }
}
