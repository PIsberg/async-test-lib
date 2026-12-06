package com.example;
import org.apache.geode.cache.*;
import java.util.concurrent.atomic.*;
/** -Dop=remove|replace -Dshortcut=LOCAL|REPLICATE|PARTITION. N threads race remove(key, value) on one present entry: exactly one may return true. */
public class RemoveKV {
  public static void main(String[] a) throws Exception {
    int threads=Integer.getInteger("threads",8), rounds=Integer.getInteger("rounds",2000);
    String op=System.getProperty("op","remove"); long totalTrue=0;
    String shortcut=System.getProperty("shortcut","LOCAL");
    Cache c=Probe.cache();
    try {
      Region<Integer,String> r=c.<Integer,String>createRegionFactory(RegionShortcut.valueOf(shortcut)).create("r");
      int bad=0, multi=0, maxTrue=0;
      for (int i=0;i<rounds;i++) {
        r.put(i,"a");
        AtomicInteger t=new AtomicInteger(); final int k=i;
        Probe.run(threads, () -> { if (op.equals("remove") ? r.remove(k,"a") : r.replace(k,"a","b")) t.incrementAndGet(); return null; });
        totalTrue+=t.get();
        if (t.get()!=1) { bad++; maxTrue=Math.max(maxTrue,t.get()); }
        if (op.equals("remove") && r.containsKey(i)) System.out.println("still present "+i);
      }
      System.out.println(op+" "+shortcut+" threads="+threads+": rounds with !=1 true = "+bad+"/"+rounds+" maxTrue="+maxTrue+" totalTrue="+totalTrue+" expected="+rounds);
    } finally { c.close(); }
  }
}
