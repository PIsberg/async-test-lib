package com.example;
import org.apache.geode.cache.*;
import org.apache.geode.cache.util.CacheListenerAdapter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Agent-free scenarios against a loner in-JVM Geode cache. */
public class Probe {
  static Cache cache() {
    return new CacheFactory().set("mcast-port","0").set("locators","").set("log-level","warn")
      .set("enable-cluster-configuration","false").set("use-cluster-configuration","false").create();
  }
  static void run(int threads, Callable<?> body) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(threads);
    CyclicBarrier b = new CyclicBarrier(threads);
    List<Future<?>> fs = new ArrayList<>();
    for (int i=0;i<threads;i++) fs.add(ex.submit(() -> { b.await(); return body.call(); }));
    for (Future<?> f: fs) f.get(120, TimeUnit.SECONDS);
    ex.shutdownNow();
  }
  public static void main(String[] a) throws Exception {
    int threads = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 500);
    String which = System.getProperty("which", "all");
    Cache c = cache();
    try {
      if (which.equals("all")||which.equals("putIfAbsent")) {
        Region<Integer,Integer> r = c.<Integer,Integer>createRegionFactory(RegionShortcut.LOCAL).create("pia");
        AtomicInteger winners = new AtomicInteger();
        for (int k=0;k<per;k++) { final int key=k; run(threads, () -> { if (r.putIfAbsent(key, 1)==null) winners.incrementAndGet(); return null; }); }
        System.out.println("putIfAbsent: winners="+winners+" expected="+per);
      }
      if (which.equals("all")||which.equals("replaceCas")) {
        Region<String,Integer> r = c.<String,Integer>createRegionFactory(RegionShortcut.LOCAL).create("cas");
        r.put("n",0);
        AtomicInteger ok = new AtomicInteger();
        run(threads, () -> { for (int i=0;i<per;i++) while (true) { Integer v=r.get("n"); if (r.replace("n",v,v+1)) { ok.incrementAndGet(); break; } } return null; });
        System.out.println("replaceCas: value="+r.get("n")+" successes="+ok+" expected="+threads*per);
      }
      if (which.equals("all")||which.equals("tx")) {
        Region<String,Integer> r = c.<String,Integer>createRegionFactory(RegionShortcut.LOCAL).create("tx");
        r.put("n",0);
        CacheTransactionManager tm = c.getCacheTransactionManager();
        AtomicInteger conflicts = new AtomicInteger();
        run(threads, () -> { for (int i=0;i<per;i++) while (true) { tm.begin(); try { int v=r.get("n"); r.put("n",v+1); tm.commit(); break; } catch (CommitConflictException e) { conflicts.incrementAndGet(); } } return null; });
        System.out.println("tx counter: value="+r.get("n")+" expected="+threads*per+" conflicts="+conflicts);
      }
      if (which.equals("all")||which.equals("txTransfer")) {
        Region<Integer,Integer> r = c.<Integer,Integer>createRegionFactory(RegionShortcut.LOCAL).create("acct");
        int accts=8; for (int i=0;i<accts;i++) r.put(i,1000);
        CacheTransactionManager tm = c.getCacheTransactionManager();
        AtomicInteger seq=new AtomicInteger(); AtomicInteger bad=new AtomicInteger();
        run(threads, () -> { Random rnd=new Random(seq.incrementAndGet()); for (int i=0;i<per;i++) { int x=rnd.nextInt(accts), y=rnd.nextInt(accts); if (x==y) continue;
          while (true) { tm.begin(); try { int vx=r.get(x), vy=r.get(y); r.put(x,vx-1); r.put(y,vy+1); tm.commit(); break; } catch (CommitConflictException e) {} }
          if (i%50==0) { // read invariant in tx snapshot
            tm.begin(); int sum=0; for (int k=0;k<accts;k++) sum+=r.get(k); tm.rollback(); if (sum!=accts*1000) bad.incrementAndGet(); } } return null; });
        int sum=0; for (int k=0;k<accts;k++) sum+=r.get(k);
        System.out.println("txTransfer: finalSum="+sum+" expected="+accts*1000+" badSnapshots="+bad);
      }
      if (which.equals("all")||which.equals("listener")) {
        AtomicInteger cr=new AtomicInteger(), up=new AtomicInteger(), de=new AtomicInteger();
        Region<Integer,Integer> r = c.<Integer,Integer>createRegionFactory(RegionShortcut.LOCAL).addCacheListener(new CacheListenerAdapter<Integer,Integer>(){
          public void afterCreate(EntryEvent<Integer,Integer> e){cr.incrementAndGet();}
          public void afterUpdate(EntryEvent<Integer,Integer> e){up.incrementAndGet();}
          public void afterDestroy(EntryEvent<Integer,Integer> e){de.incrementAndGet();}}).create("lis");
        AtomicInteger myCr=new AtomicInteger(), myUp=new AtomicInteger(), myDe=new AtomicInteger();
        run(threads, () -> { Random rnd=new Random(); for (int i=0;i<per;i++) { int k=rnd.nextInt(16);
          int op=rnd.nextInt(3);
          if (op==0) { if (r.putIfAbsent(k,i)==null) myCr.incrementAndGet(); }
          else if (op==1) { Integer old=r.get(k); if (old!=null && r.replace(k,old,i)) myUp.incrementAndGet(); }
          else { Integer old=r.get(k); if (old!=null && r.remove(k,old)) myDe.incrementAndGet(); } } return null; });
        Thread.sleep(500);
        System.out.println("listener: create "+cr+"/"+myCr+" update "+up+"/"+myUp+" destroy "+de+"/"+myDe);
      }
      if (which.equals("all")||which.equals("expiry")) {
        Region<Integer,Integer> r = c.<Integer,Integer>createRegionFactory(RegionShortcut.LOCAL).setEntryTimeToLive(new ExpirationAttributes(1, ExpirationAction.DESTROY)).create("ttl");
        AtomicInteger dest=new AtomicInteger();
        run(threads, () -> { for (int i=0;i<per;i++) r.put(i%64,i); return null; });
        Thread.sleep(4000);
        System.out.println("expiry: size after ttl="+r.size()+" expected=0");
      }
      if (which.equals("all")||which.equals("evict")) {
        int max=100;
        Region<Integer,byte[]> r = c.<Integer,byte[]>createRegionFactory(RegionShortcut.LOCAL).setEvictionAttributes(EvictionAttributes.createLRUEntryAttributes(max, EvictionAction.LOCAL_DESTROY)).create("ev");
        run(threads, () -> { Random rnd=new Random(); for (int i=0;i<per*4;i++) r.put(rnd.nextInt(100000), new byte[8]); return null; });
        Thread.sleep(500);
        System.out.println("evict: size="+r.size()+" max="+max);
      }
    } finally { c.close(); }
  }
}
