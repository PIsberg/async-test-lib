package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*;
/** Many threads create, use and drop their own single tables through one shared ShardingSphereDataSource while others query a sharded table. */
public class Ddl {
  static String key(Throwable e){ String m=String.valueOf(e.getMessage()).split("\n")[0]; m=m.replaceAll("'t_tmp_[0-9_]+'","T").replaceAll("key:[0-9]+","key:N").replaceAll("[0-9]{10,}","N"); return e.getClass().getSimpleName()+"|"+(m.length()>90?m.substring(0,90):m); }
  static final Object LOCK=new Object();
  public static void main(String[] a) throws Exception {
    int threads=Integer.getInteger("threads",16), per=Integer.getInteger("per",30);
    DataSource ds=Smoke.make("ddl");
    AtomicLong ok=new AtomicLong(), bad=new AtomicLong(), readBad=new AtomicLong(); ConcurrentHashMap<String,AtomicInteger> errs=new ConcurrentHashMap<>(); ConcurrentHashMap<String,Throwable> stacks=new ConcurrentHashMap<>();
    ExecutorService ex=Executors.newFixedThreadPool(threads); CountDownLatch go=new CountDownLatch(1); List<Future<?>> fs=new ArrayList<>();
    for(int t=0;t<threads;t++){ final int id=t; fs.add(ex.submit(()->{ go.await();
      for(int i=0;i<per;i++){ synchronized(Boolean.getBoolean("lockall")?LOCK:new Object()){
        String tn="t_tmp_"+id+"_"+i;
        String stage="create"; try(Connection c=ds.getConnection(); Statement s=c.createStatement()){
          synchronized(Boolean.getBoolean("lockddl")?LOCK:new Object()){ s.execute("CREATE TABLE "+tn+" (id INT PRIMARY KEY, v VARCHAR(10))"); }
          stage="insert"; s.execute("INSERT INTO "+tn+" VALUES (1,'a')"); stage="count";
          try(ResultSet r=s.executeQuery("SELECT count(*) FROM "+tn)){ r.next(); if(r.getInt(1)!=1) bad.incrementAndGet(); else ok.incrementAndGet(); }
          stage="drop"; synchronized(Boolean.getBoolean("lockddl")?LOCK:new Object()){ s.execute("DROP TABLE "+tn); }
        } catch(Throwable e){ bad.incrementAndGet(); stacks.putIfAbsent(e.getClass().getName(),e); errs.computeIfAbsent(stage+":"+key(e),k->new AtomicInteger()).incrementAndGet(); }
        try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ p.setInt(1,id); p.setString(2,"s"); p.executeUpdate(); } catch(Throwable e){ readBad.incrementAndGet(); stacks.putIfAbsent("W:"+e.getClass().getName(),e); errs.computeIfAbsent("W:"+key(e),k->new AtomicInteger()).incrementAndGet(); }
      } } return null; })); }
    go.countDown(); for(Future<?> f:fs) f.get(); ex.shutdown();
    if(Boolean.getBoolean("stacks")) stacks.forEach((k,v)->{ System.out.println("--- "+k); StackTraceElement[] st=v.getStackTrace(); for(int i=0;i<Math.min(14,st.length);i++) System.out.println("   "+st[i]); Throwable c=v.getCause(); while(c!=null){ System.out.println("  cause "+c); st=c.getStackTrace(); for(int i=0;i<Math.min(10,st.length);i++) System.out.println("     "+st[i]); c=c.getCause(); } });
    System.out.println("DDL ok="+ok+" bad="+bad+" writeBad="+readBad+" errors="+errs);
  }
}
