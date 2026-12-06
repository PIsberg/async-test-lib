package com.example;
import org.apache.geode.cache.*;
import org.apache.geode.cache.util.CacheListenerAdapter;
import java.util.*;
import java.util.concurrent.atomic.*;
/** Listener afterDestroy accounting: remove(k,v) / remove(k) successes vs events. */
public class Lis {
  public static void main(String[] a) throws Exception {
    int threads=Integer.getInteger("threads",8), per=Integer.getInteger("per",500);
    String mode=System.getProperty("mode","removeKV"); int keys=Integer.getInteger("keys",16);
    Cache c=Probe.cache();
    try {
      AtomicInteger cr=new AtomicInteger(), de=new AtomicInteger(), inv=new AtomicInteger();
      Region<Integer,Integer> r=c.<Integer,Integer>createRegionFactory(RegionShortcut.LOCAL).addCacheListener(new CacheListenerAdapter<Integer,Integer>(){
        public void afterCreate(EntryEvent<Integer,Integer> e){cr.incrementAndGet();}
        public void afterDestroy(EntryEvent<Integer,Integer> e){de.incrementAndGet();}}).create("lis");
      AtomicInteger myCr=new AtomicInteger(), myDe=new AtomicInteger();
      Probe.run(threads, () -> { Random rnd=new Random(); for (int i=0;i<per;i++) { int k=rnd.nextInt(keys);
        if (rnd.nextBoolean()) { if (r.putIfAbsent(k,i)==null) myCr.incrementAndGet(); }
        else { switch(mode) {
          case "removeKV": { Integer old=r.get(k); if (old!=null && r.remove(k,old)) myDe.incrementAndGet(); break; }
          case "remove": { if (r.remove(k)!=null) myDe.incrementAndGet(); break; }
          case "destroy": { try { r.destroy(k); myDe.incrementAndGet(); } catch (EntryNotFoundException e) {} break; }
        } } } return null; });
      Thread.sleep(500);
      System.out.println(mode+": create "+cr+"/"+myCr+" destroyEvents="+de+" successfulRemoves="+myDe+" lostEvents="+(myDe.get()-de.get()));
    } finally { c.close(); }
  }
}
