package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*;
/** Snowflake keys: eight threads insert through one shared datasource while one thread (optionally) creates and drops single tables, which rebuilds the rules. */
public class KeyDup {
  public static void main(String[] a) throws Exception {
    boolean ddl=Boolean.parseBoolean(System.getProperty("ddl","true")); int per=Integer.getInteger("per",3000);
    DataSource ds=Smoke.make("keydup"); AtomicLong ok=new AtomicLong(), dup=new AtomicLong(), other=new AtomicLong(); AtomicBoolean stop=new AtomicBoolean(); AtomicLong ddls=new AtomicLong();
    ConcurrentHashMap<String,AtomicInteger> errs=new ConcurrentHashMap<>();
    Thread d=new Thread(()->{ int i=0; while(!stop.get()){ String n="t_k"+(i++); try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ s.execute("CREATE TABLE "+n+" (id INT PRIMARY KEY)"); s.execute("DROP TABLE "+n); ddls.incrementAndGet(); }catch(Throwable e){ errs.computeIfAbsent("ddl:"+e.getClass().getSimpleName(),k->new AtomicInteger()).incrementAndGet(); } } });
    if(ddl) d.start();
    ExecutorService ex=Executors.newFixedThreadPool(8); CountDownLatch go=new CountDownLatch(1); List<Future<?>> fs=new ArrayList<>();
    for(int t=0;t<8;t++){ final int id=t; fs.add(ex.submit(()->{ go.await(); for(int i=0;i<per;i++){
      try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ p.setInt(1,id); p.setString(2,"s"); p.executeUpdate(); ok.incrementAndGet(); }
      catch(Throwable e){ String m=String.valueOf(e.getMessage()); if(m.contains("Unique index or primary key")) dup.incrementAndGet(); else { other.incrementAndGet(); errs.computeIfAbsent(e.getClass().getSimpleName()+"|"+m.split("\n")[0].replaceAll("[0-9]+","N"),k->new AtomicInteger()).incrementAndGet(); } } } return null; })); }
    go.countDown(); for(Future<?> f:fs) f.get(); stop.set(true); if(ddl) d.join(); ex.shutdown();
    System.out.println("KEYS ddl="+ddl+" inserted="+ok+" duplicateKey="+dup+" otherErrors="+other+" ddlRounds="+ddls+" "+errs);
    System.exit(0);
  }
}
