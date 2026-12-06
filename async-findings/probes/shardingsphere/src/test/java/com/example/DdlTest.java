package com.example;
import java.sql.*; import java.util.ConcurrentModificationException; import javax.sql.DataSource; import java.util.concurrent.atomic.*; import java.util.concurrent.*; import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.*; import se.deversity.asynctest.AsyncTest;

/** Eight workers share one ShardingSphereDataSource; each creates, uses and drops its own single table, and inserts into the sharded t_order. */
class DdlTest {
  static DataSource ds; static final AtomicInteger seq=new AtomicInteger();
  static final ConcurrentHashMap<String,AtomicInteger> errs=new ConcurrentHashMap<>(); static void err(Throwable e){ String m=String.valueOf(e.getMessage()).split("\\n")[0]; errs.computeIfAbsent(e.getClass().getSimpleName()+"|"+(m.length()>100?m.substring(0,100):m).replaceAll("t_at_[0-9]+","T"),k->new AtomicInteger()).incrementAndGet(); }
  static final AtomicLong ok=new AtomicLong(), createdButUnknown=new AtomicLong(), otherFail=new AtomicLong(), dupKey=new AtomicLong(), cme=new AtomicLong();
  @BeforeAll static void start() throws Exception { ds=Smoke.make("ddltest"); }

  @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void work() {
    String tn="t_at_"+seq.getAndIncrement();
    try(Connection c=ds.getConnection(); Statement s=c.createStatement()){
      s.execute("CREATE TABLE "+tn+" (id INT PRIMARY KEY, v VARCHAR(10))");
      try { s.execute("INSERT INTO "+tn+" VALUES (1,'a')"); ok.incrementAndGet(); }
      catch(Throwable e){ err(e); if(e.getClass().getSimpleName().equals("TableNotFoundException")) createdButUnknown.incrementAndGet(); else otherFail.incrementAndGet(); }
      s.execute("DROP TABLE "+tn);
    } catch(Throwable e){ err(e); if(e instanceof ConcurrentModificationException || e.toString().contains("ConcurrentModification")) cme.incrementAndGet(); otherFail.incrementAndGet(); }
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ p.setInt(1,1); p.setString(2,"s"); p.executeUpdate(); }
    catch(Throwable e){ err(e); if(String.valueOf(e.getMessage()).contains("Unique index or primary key")) dupKey.incrementAndGet(); else otherFail.incrementAndGet(); }
  }
  @AfterAll static void report(){ System.out.println("RESULT ok="+ok+" createdButUnknown="+createdButUnknown+" otherFail="+otherFail+" dupKey="+dupKey+" cme="+cme+" of "+seq+" "+errs); }
}
