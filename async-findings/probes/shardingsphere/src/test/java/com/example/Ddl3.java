package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.concurrent.*;
/** Two threads, DDL serialized by a lock: does a table created by one thread stay visible while the other creates its own? */
public class Ddl3 { static final Object LOCK=new Object();
  public static void main(String[] a) throws Exception { DataSource ds=Smoke.make("ddl3");
  CyclicBarrier b=new CyclicBarrier(2); ExecutorService ex=Executors.newFixedThreadPool(2);
  for(int t=0;t<2;t++){ final int id=t; ex.submit(()->{ try{ b.await(); for(int i=0;i<3;i++){ String n="t_x"+id+"_"+i;
    try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ synchronized(LOCK){ s.execute("CREATE TABLE "+n+" (id INT PRIMARY KEY, v VARCHAR(10))"); } Thread.sleep(Long.getLong("pause",0));
      try{ s.execute("INSERT INTO "+n+" VALUES (1,'a')"); System.out.println(n+" insert ok"); }
      catch(Throwable e){ System.out.println(n+" insert FAILED "+e.getClass().getSimpleName()); Thread.sleep(1000);
        try{ s.execute("INSERT INTO "+n+" VALUES (1,'a')"); System.out.println(n+" retry after 1s ok"); }catch(Throwable e2){ System.out.println(n+" retry after 1s FAILED "+e2.getClass().getSimpleName()); } }
    } } }catch(Throwable e){ e.printStackTrace(System.out);} return null; }); }
  ex.shutdown(); ex.awaitTermination(60,TimeUnit.SECONDS); System.exit(0);
} }
