package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*; import se.deversity.asynctest.AsyncTest;

/** Workers run a multi-shard SELECT with their interrupt flag set (as a cancelled task would): ExecutorEngine returns a short result and no exception. */
class InterruptTest {
  static DataSource ds; static final AtomicLong full=new AtomicLong(), partial=new AtomicLong(), threw=new AtomicLong();
  @BeforeAll static void start() throws Exception { ds=Smoke.make("intrtest");
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ for(int i=0;i<40;i++){ p.setInt(1,i); p.setString(2,"x"); p.executeUpdate(); } } }

  @AsyncTest(threads = 4, invocations = 50, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
  void select() {
    int n=0;
    try(Connection c=ds.getConnection()){
      Thread.currentThread().interrupt();
      try(Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT order_id FROM t_order")){ while(r.next()) n++; }
      if(n==40) full.incrementAndGet(); else partial.incrementAndGet();
    } catch(Throwable e){ threw.incrementAndGet(); } finally { Thread.interrupted(); }
  }
  @AfterAll static void report(){ System.out.println("RESULT full="+full+" partial="+partial+" threw="+threw); }
}
