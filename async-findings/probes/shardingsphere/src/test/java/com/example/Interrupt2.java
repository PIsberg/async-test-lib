package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*;
/** A real mid-flight interrupt: the async shard is slow, the caller is interrupted while waiting for it. */
public class Interrupt2 {
  public static int slp(long ms) throws Exception { if (Thread.currentThread().getName().contains("Execute")) Thread.sleep(ms); return 0; }
  public static void main(String[] a) throws Exception {
    DataSource ds=Smoke.make("intr2");
    for(int i=0;i<2;i++) try(Connection c=org.h2.jdbcx.JdbcDataSource.class.getConstructor().newInstance()==null?null:java.sql.DriverManager.getConnection("jdbc:h2:mem:intr2_ds"+i+";DB_CLOSE_DELAY=-1;MODE=MySQL","sa","")){ c.createStatement().execute("CREATE ALIAS IF NOT EXISTS SLP FOR \"com.example.Interrupt2.slp\""); }
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ for(int i=0;i<40;i++){ p.setInt(1,i);p.setString(2,"x");p.executeUpdate(); } }
    final Thread main=Thread.currentThread();
    new Thread(()->{ try{Thread.sleep(150);}catch(Exception e){} main.interrupt(); }).start();
    int n=0; String err=null;
    try(Connection c=ds.getConnection(); Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT order_id FROM t_order WHERE SLP(1000)=0")){ while(r.next()) n++; } catch(Throwable t){err=t.toString();}
    System.out.println("select rows="+n+" of 40 err="+err+" flag="+Thread.interrupted());
    // update across both shards while interrupted
    Thread.currentThread().interrupt();
    int upd=-1; err=null;
    try(Connection c=ds.getConnection(); Statement s=c.createStatement()){ upd=s.executeUpdate("UPDATE t_order SET status='y' "); } catch(Throwable t){err=t.toString();}
    System.out.println("update affected="+upd+" of 40 err="+err+" flag="+Thread.interrupted());
    Thread.sleep(300);
    int[] y=new int[2];
    for(int i=0;i<2;i++) try(Connection c=java.sql.DriverManager.getConnection("jdbc:h2:mem:intr2_ds"+i+";DB_CLOSE_DELAY=-1;MODE=MySQL","sa","")){ for(int t=0;t<2;t++){ ResultSet r=c.createStatement().executeQuery("SELECT count(*) FROM t_order_"+t+" WHERE status='y'"); r.next(); y[i]+=r.getInt(1);} }
    System.out.println("rows with status y per shard db: ds_0="+y[0]+" ds_1="+y[1]);
    System.exit(0);
  }
}
