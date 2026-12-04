package com.example;

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.ODatabaseType;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.record.*;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import java.util.logging.*;

/**
 * No threads, no timing: two sessions on one thread, the steps in a fixed order. One transaction creates an
 * edge to a vertex, the other deletes that vertex. One of them has to fail, or the edge has to go.
 */
public final class Interleave {
    public static void main(String[] args) throws Exception {
        Logger.getLogger("").setLevel(Level.SEVERE);
        for (ODatabaseType type : new ODatabaseType[] {ODatabaseType.PLOCAL, ODatabaseType.MEMORY}) {
            try (Db db = Db.start(type)) {
                db.ddl("create class IV extends V", "create class IE extends E");
                int n = 0;
                for (String order : new String[] {"edge-then-delete, sequential", "delete-then-edge, sequential",
                        "both begin; edge commits; delete commits", "both begin; delete commits; edge commits"}) {
                    for (String existing : new String[] {"", " (target already has an edge)"}) {
                        System.out.println(type + " " + order + existing + ": " + run(db, ++n, order, !existing.isEmpty()));
                    }
                }
            }
        }
        for (ODatabaseType type : new ODatabaseType[] {ODatabaseType.PLOCAL, ODatabaseType.MEMORY}) {
            try (Db db = Db.start(type)) {
                db.ddl("create class Doc", "create class Log");
                int n = 100;
                for (String second : new String[] {"updates it", "updates it and inserts a log record", "deletes it"}) {
                    for (boolean fresh : new boolean[] {true, false}) {
                        System.out.println(type + " DOC both begin; first deletes and commits; second " + second
                                + (fresh ? " (record never updated before)" : " (record updated once before)") + ": " + doc(db, ++n, second, fresh));
                    }
                }
                System.out.println(type + " DOC both begin; first updates and commits; second updates it: " + control(db, ++n));
            }
        }
        System.exit(0);
    }

    static String doc(Db db, int n, String second, boolean fresh) {
        db.ddl("insert into Doc set k = " + n + ", v = 0");
        if (!fresh) db.ddl("update Doc set v = 1 where k = " + n);
        ORID id = Plain.rid(db, "select from Doc where k = " + n);
        ODatabaseSession a = db.session();
        ODatabaseSession b = db.session();
        Step first = prepareDelete(a, id);
        b.activateOnCurrentThread();
        b.begin();
        OElement mine = b.load(id);
        Step then = () -> {
            if (second.startsWith("deletes")) {
                mine.delete();
                return;
            }
            mine.setProperty("v", 42);
            mine.save();
            if (second.endsWith("log record")) {
                OElement log = b.newElement("Log");
                log.setProperty("about", n);
                log.save();
            }
        };
        String r = "first " + commit(a, first) + "; second " + commit(b, then);
        a.activateOnCurrentThread();
        a.close();
        b.activateOnCurrentThread();
        b.close();
        return r + "; record exists=" + (db.one("select count(*) as n from Doc where k = " + n) == 1)
                + (second.endsWith("log record") ? ", log records=" + db.one("select count(*) as n from Log where about = " + n) : "");
    }

    static String control(Db db, int n) {
        db.ddl("insert into Doc set k = " + n + ", v = 0");
        ORID id = Plain.rid(db, "select from Doc where k = " + n);
        ODatabaseSession a = db.session();
        ODatabaseSession b = db.session();
        a.activateOnCurrentThread();
        a.begin();
        OElement one = a.load(id);
        b.activateOnCurrentThread();
        b.begin();
        OElement two = b.load(id);
        String r = "first " + commit(a, () -> {
            one.setProperty("v", 1);
            one.save();
        }) + "; second " + commit(b, () -> {
            two.setProperty("v", 2);
            two.save();
        });
        a.activateOnCurrentThread();
        a.close();
        b.activateOnCurrentThread();
        b.close();
        return r + "; v=" + db.one("select v as n from Doc where k = " + n);
    }

    static String run(Db db, int n, String order, boolean existing) {
        db.ddl("create vertex IV set k = 'hub" + n + "'", "create vertex IV set k = 'target" + n + "'");
        if (existing) {
            db.ddl("create vertex IV set k = 'other" + n + "'",
                    "create edge IE from (select from IV where k = 'other" + n + "') to (select from IV where k = 'target" + n + "')");
        }
        ORID hub = Plain.rid(db, "select from IV where k = 'hub" + n + "'");
        ORID target = Plain.rid(db, "select from IV where k = 'target" + n + "'");
        ODatabaseSession linker = db.session();
        ODatabaseSession deleter = db.session();
        String link = "edge not attempted", delete = "delete not attempted";
        boolean concurrent = order.startsWith("both");
        if (concurrent) {
            Step l = prepareLink(linker, hub, target);
            Step d = prepareDelete(deleter, target);
            if (order.endsWith("edge commits; delete commits")) {
                link = "edge " + commit(linker, l);
                delete = "delete " + commit(deleter, d);
            } else {
                delete = "delete " + commit(deleter, d);
                link = "edge " + commit(linker, l);
            }
        } else if (order.startsWith("edge-then")) {
            link = "edge " + commit(linker, prepareLink(linker, hub, target));
            delete = "delete " + commit(deleter, prepareDelete(deleter, target));
        } else {
            delete = "delete " + commit(deleter, prepareDelete(deleter, target));
            linker.activateOnCurrentThread();
            if (linker.load(target) == null) {
                link = "edge not attempted, the target no longer loads";
            } else {
                link = "edge " + commit(linker, prepareLink(linker, hub, target));
            }
        }
        linker.activateOnCurrentThread();
        linker.close();
        deleter.activateOnCurrentThread();
        deleter.close();
        StringBuilder left = new StringBuilder();
        try (ODatabaseSession s = db.session(); OResultSet r = s.query("select from IE where out = ? or in = ?", hub, target)) {
            while (r.hasNext()) {
                OEdge e = r.next().getElement().get().asEdge().get();
                left.append(" edge[out exists=").append(Plain.exists(s, e.getProperty("out")))
                        .append(", in exists=").append(Plain.exists(s, e.getProperty("in"))).append("]");
            }
        }
        long hubOut = db.one("select out('IE').size() as n from IV where k = 'hub" + n + "'");
        return link + "; " + delete + "; edges left:" + (left.length() == 0 ? " none" : left) + "; hub.out('IE') size=" + hubOut;
    }

    interface Step {
        void change();
    }

    static Step prepareLink(ODatabaseSession s, ORID hub, ORID target) {
        s.activateOnCurrentThread();
        s.begin();
        OVertex from = s.<OElement>load(hub).asVertex().get();
        OVertex to = s.<OElement>load(target).asVertex().get();
        return () -> from.addEdge(to, "IE").save();
    }

    static Step prepareDelete(ODatabaseSession s, ORID target) {
        s.activateOnCurrentThread();
        s.begin();
        OElement t = s.load(target);
        return t::delete;
    }

    static String commit(ODatabaseSession s, Step step) {
        s.activateOnCurrentThread();
        try {
            step.change();
            s.commit();
            return "committed";
        } catch (Exception e) {
            if (s.getTransaction().isActive()) s.rollback();
            return "refused " + e.getClass().getSimpleName();
        }
    }
}
