package com.example;

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.ODatabaseType;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.record.*;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import java.util.logging.*;

/** The same race without transactions, and what a dangling edge does to later work, including after a reopen. */
public final class After {
    public static void main(String[] args) throws Exception {
        Logger.getLogger("").setLevel(Level.SEVERE);
        try (Db db = Db.start(ODatabaseType.PLOCAL)) {
            db.ddl("create class Doc", "create class IV extends V", "create class IE extends E");

            db.ddl("insert into Doc set k = 1, v = 0");
            ORID id = Plain.rid(db, "select from Doc where k = 1");
            ODatabaseSession a = db.session();
            ODatabaseSession b = db.session();
            b.activateOnCurrentThread();
            OElement mine = b.load(id);
            a.activateOnCurrentThread();
            a.load(id).delete();
            b.activateOnCurrentThread();
            mine.setProperty("v", 42);
            String saved;
            try {
                mine.save();
                saved = "returned normally";
            } catch (Exception e) {
                saved = "threw " + e.getClass().getSimpleName();
            }
            b.close();
            a.activateOnCurrentThread();
            a.close();
            System.out.println("AFTER autocommit save of a record another session deleted: " + saved + "; record exists="
                    + (db.one("select count(*) as n from Doc where k = 1") == 1));

            db.ddl("create vertex IV set k = 'hub'", "create vertex IV set k = 'target'");
            ORID hub = Plain.rid(db, "select from IV where k = 'hub'");
            ORID target = Plain.rid(db, "select from IV where k = 'target'");
            ODatabaseSession linker = db.session();
            ODatabaseSession deleter = db.session();
            Interleave.Step link = Interleave.prepareLink(linker, hub, target);
            Interleave.Step delete = Interleave.prepareDelete(deleter, target);
            String d = Interleave.commit(deleter, delete);
            String l = Interleave.commit(linker, link);
            linker.activateOnCurrentThread();
            linker.close();
            deleter.activateOnCurrentThread();
            deleter.close();
            System.out.println("AFTER delete " + d + ", edge " + l);
            look(db, "now");
            db.reopen();
            look(db, "after close and reopen");
            for (String statement : new String[] {"select expand(out('IE')) from IV where k = 'hub'", "select expand(in) from IE",
                    "match {class: IV, as: a}-IE->{as: b} return a.k, b.k", "delete vertex IV where k = 'hub'"}) {
                try (ODatabaseSession s = db.session(); OResultSet r = s.command(statement)) {
                    StringBuilder rows = new StringBuilder();
                    int n = 0;
                    while (r.hasNext()) {
                        rows.append(' ').append(r.next().toJSON());
                        n++;
                    }
                    System.out.println("AFTER " + statement + " -> " + n + " row(s)" + rows);
                } catch (Exception e) {
                    System.out.println("AFTER " + statement + " -> " + Plain.brief(e));
                }
            }
            look(db, "after deleting the hub");
        }
        System.exit(0);
    }

    static void look(Db db, String when) {
        System.out.println("AFTER " + when + ": edge records=" + db.one("select count(*) as n from IE") + ", vertices=" + db.one("select count(*) as n from IV"));
    }
}
