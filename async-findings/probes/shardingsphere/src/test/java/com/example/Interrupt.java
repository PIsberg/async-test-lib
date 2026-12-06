package com.example;
import java.sql.*; import javax.sql.DataSource;
/** A thread whose interrupt flag is set runs a multi-shard SELECT: does it get all rows, an exception, or a silent partial result? */
public class Interrupt {
  public static void main(String[] a) throws Exception {
    DataSource ds=Smoke.make("intr");
    int expected=0;
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ for(int i=0;i<40;i++){ p.setInt(1,i);p.setString(2,"x");p.executeUpdate(); expected++; } }
    int normal=count(ds,false), interrupted=count(ds,true);
    System.out.println("expected="+expected+" normal="+normal+" interrupted="+interrupted);
  }
  static int count(DataSource ds, boolean intr) {
    try(Connection c=ds.getConnection()){
      if(intr) Thread.currentThread().interrupt();
      int n=0;
      try(Statement s=c.createStatement(); ResultSet r=s.executeQuery("SELECT order_id FROM t_order")){ while(r.next()) n++; }
      System.out.println("  flag after query="+Thread.interrupted());
      return n;
    } catch(Throwable t){ System.out.println("  threw "+t); return -1; }
  }
}
