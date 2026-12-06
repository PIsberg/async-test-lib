package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*; import se.deversity.asynctest.AsyncTest;
import static org.junit.jupiter.api.Assertions.*;

/** Eight workers share one ShardingSphereDataSource: local transactions across two shard databases, autocommit inserts, multi-shard counts. */
class ShardTest {
  static DataSource ds; static final AtomicLong committed=new AtomicLong(), autocommit=new AtomicLong(), failed=new AtomicLong(), badCount=new AtomicLong();
  static final AtomicReference<Throwable> firstErr=new AtomicReference<>(); static final AtomicInteger seq=new AtomicInteger(); static final ConcurrentHashMap<Integer,Boolean> rolledBackUsers=new ConcurrentHashMap<>();
  @BeforeAll static void start() throws Exception { ds=Smoke.make("shardtest"); }

  @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
  void work() {
    int n=seq.getAndIncrement(); int user=n*2; // even user -> ds_0, odd -> ds_1: use user and user+1 in one tx
    try(Connection c=ds.getConnection()){
      c.setAutoCommit(false);
      try(PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){
        p.setInt(1,user); p.setString(2,"tx"+n); p.executeUpdate(); p.setInt(1,user+1); p.setString(2,"tx"+n); p.executeUpdate();
      }
      if(n%3==0){ c.rollback(); rolledBackUsers.put(n,true);} else { c.commit(); committed.addAndGet(2);} 
    } catch(Throwable t){ failed.incrementAndGet(); firstErr.compareAndSet(null,t); }
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){
      p.setInt(1,n); p.setString(2,"ac"+n); p.executeUpdate(); autocommit.incrementAndGet();
    } catch(Throwable t){ failed.incrementAndGet(); firstErr.compareAndSet(null,t); }
    try(Connection c=ds.getConnection(); Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT count(*) FROM t_order")){ r.next(); r.getLong(1); } catch(Throwable t){ failed.incrementAndGet(); firstErr.compareAndSet(null,t); }
  }

  @AfterAll static void report() throws Exception {
    long rows; try(Connection c=ds.getConnection(); ResultSet r=c.createStatement().executeQuery("SELECT count(*) FROM t_order")){ r.next(); rows=r.getLong(1);} 
    long rolledRows; try(Connection c=ds.getConnection(); ResultSet r=c.createStatement().executeQuery("SELECT count(*) FROM t_order WHERE status LIKE 'tx%'")){ r.next(); rolledRows=r.getLong(1);} 
    if(firstErr.get()!=null) firstErr.get().printStackTrace(System.out); System.out.println("RESULT rows="+rows+" expected="+(committed.get()+autocommit.get())+" tx-rows="+rolledRows+" expected-tx="+committed.get()+" failed="+failed);
  }
}
