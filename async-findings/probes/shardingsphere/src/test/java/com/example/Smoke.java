package com.example;
import java.sql.*; import javax.sql.DataSource; import java.util.*;
import org.apache.shardingsphere.driver.api.yaml.YamlShardingSphereDataSourceFactory;
import org.h2.jdbcx.JdbcDataSource;
public class Smoke {
  public static DataSource make(String tag) throws Exception {
    Map<String,DataSource> m=new LinkedHashMap<>();
    for(int i=0;i<2;i++){ com.zaxxer.hikari.HikariDataSource d=new com.zaxxer.hikari.HikariDataSource(); d.setJdbcUrl("jdbc:h2:mem:"+tag+"_ds"+i+";DB_CLOSE_DELAY=-1;MODE=MySQL"); d.setUsername("sa"); d.setPassword(""); d.setMaximumPoolSize(Integer.getInteger("pool",32)); m.put("ds_"+i,d);}
    for(DataSource d:m.values()) try(Connection c=d.getConnection(); Statement st=c.createStatement()){ for(int i=0;i<2;i++) st.execute("CREATE TABLE IF NOT EXISTS t_order_"+i+" (order_id BIGINT PRIMARY KEY, user_id INT, status VARCHAR(20))"); }
    String y="""
mode:
  type: Standalone
rules:
- !SHARDING
  tables:
    t_order:
      actualDataNodes: 'ds_${0..1}.t_order_${0..1}'
      databaseStrategy: {standard: {shardingColumn: USER_ID, shardingAlgorithmName: dbmod}}
      tableStrategy: {standard: {shardingColumn: ORDER_ID, shardingAlgorithmName: tbmod}}
      keyGenerateStrategy: {column: ORDER_ID, keyGeneratorName: snow}
  shardingAlgorithms:
    dbmod: {type: INLINE, props: {algorithm-expression: 'ds_${USER_ID % 2}'}}
    tbmod: {type: INLINE, props: {algorithm-expression: 't_order_${ORDER_ID % 2}'}}
  keyGenerators:
    snow: {type: SNOWFLAKE}
props:
  sql-show: false
""";
    DataSource ds=YamlShardingSphereDataSourceFactory.createDataSource(m,y.getBytes());
    return ds;
  }
  public static void main(String[] a) throws Exception {
    DataSource ds=make("smoke");
    try(Connection c=ds.getConnection(); PreparedStatement p=c.prepareStatement("INSERT INTO t_order(user_id,status) VALUES(?,?)")){ p.setInt(1,3);p.setString(2,"x");p.executeUpdate();}
    try(Connection c=ds.getConnection(); ResultSet r=c.createStatement().executeQuery("SELECT count(*) FROM t_order")){r.next();System.out.println("count="+r.getInt(1));}
  }
}
