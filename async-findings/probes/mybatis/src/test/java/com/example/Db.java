package com.example;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.apache.ibatis.annotations.CacheNamespace;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;

/** An in-memory H2 behind a MyBatis factory whose one mapper has the second-level cache on. */
final class Db {
    public record Row(int id, String name, int version) implements java.io.Serializable {
    }

    @CacheNamespace
    public interface Users {
        @Select("select id, name, version from users where id = #{id}")
        Row byId(@Param("id") int id);

        @Select("<script>select id, name, version from users where <if test='even'>mod(id, 2) = 0 and</if> id in "
                + "<foreach collection='ids' item='i' open='(' separator=',' close=')'>#{i}</foreach> order by id</script>")
        List<Row> in(@Param("ids") List<Integer> ids, @Param("even") boolean even);

        @Update("update users set version = version + 1 where id = #{id}")
        int bump(@Param("id") int id);
    }

    static final int ROWS = 64;
    final JdbcDataSource ds = new JdbcDataSource();
    final SqlSessionFactory factory;

    Db(String name) {
        try {
            ds.setURL("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1");
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("create table users(id int primary key, name varchar(32), version int)");
                for (int i = 0; i < ROWS; i++) s.execute("insert into users values(" + i + ", 'user-" + i + "', 0)");
            }
            Configuration cfg = new Configuration(new Environment("t", new JdbcTransactionFactory(), ds));
            cfg.addMapper(Users.class);
            factory = new SqlSessionFactoryBuilder().build(cfg);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    int committedVersion(int id) {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("select version from users where id = " + id)) {
            r.next();
            return r.getInt(1);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
