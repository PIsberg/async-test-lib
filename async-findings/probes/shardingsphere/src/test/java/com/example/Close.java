package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*;
/** ShardingSphereDataSource.close() while eight threads query: do all of them end, and with what? */
public class Close {
  public static void main(String[] a) throws Exception {
    DataSource ds=Smoke.make("close"); AtomicLong ok=new AtomicLong(); ConcurrentHashMap<String,AtomicInteger> errs=new ConcurrentHashMap<>();
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ for(int i=0;i<20;i++){ p.setInt(1,i); p.setString(2,"x"); p.executeUpdate(); } }
    ExecutorService ex=Executors.newFixedThreadPool(8); List<Future<?>> fs=new ArrayList<>(); AtomicBoolean closed=new AtomicBoolean();
    for(int t=0;t<8;t++) fs.add(ex.submit(()->{ long end=System.nanoTime()+4_000_000_000L; while(System.nanoTime()<end){ try(Connection c=ds.getConnection(); Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT order_id FROM t_order")){ int n=0; while(r.next()) n++; ok.incrementAndGet(); } catch(Throwable e){ errs.computeIfAbsent((closed.get()?"after-close:":"before-close:")+e.getClass().getSimpleName(),k->new AtomicInteger()).incrementAndGet(); if(closed.get()) return null; } } return null; }));
    Thread.sleep(500); closed.set(true); long t0=System.nanoTime(); ((AutoCloseable)ds).close(); System.out.println("close() took "+(System.nanoTime()-t0)/1_000_000+" ms");
    int stuck=0; for(Future<?> f:fs){ try{ f.get(15,TimeUnit.SECONDS);}catch(TimeoutException e){stuck++;} }
    System.out.println("CLOSE ok="+ok+" stuckWorkers="+stuck+" errs="+errs); System.exit(0);
  }
}
