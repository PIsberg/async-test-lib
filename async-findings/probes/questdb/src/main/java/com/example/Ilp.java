package com.example;

import java.net.URI;
import java.net.http.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Line protocol over HTTP: concurrent senders create the table and its columns as they go. */
public final class Ilp {
    public static void main(String[] args) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        try (Db db = Db.start(); Connection admin = db.connect()) {
            for (int run = 0; run < 5; run++) {
                String t = "ilp" + run;
                Set<Long> acked = ConcurrentHashMap.newKeySet();
                Map<String, Integer> errors = new ConcurrentSkipListMap<>();
                List<Throwable> failures = Plain.run(8, w -> {
                    for (int i = 0; i < 150; i++) {
                        // A shared new column every ten rows (every sender races to add it) and an own one.
                        String line = t + ",k=s" + (i % 13) + " w=" + w + "i,i=" + i + "i,shared" + (i / 10) + "=" + (w * 100000 + i) + "i,own_" + w + "_" + (i / 50) + "=" + i + "i\n";
                        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:19000/write"))
                                .timeout(java.time.Duration.ofSeconds(60))
                                .POST(HttpRequest.BodyPublishers.ofString(line)).build(), HttpResponse.BodyHandlers.ofString());
                        if (r.statusCode() / 100 == 2) {
                            acked.add(w * 100000L + i);
                        } else {
                            errors.merge(r.statusCode() + " " + Plain.brief(new RuntimeException(r.body())), 1, Integer::sum);
                        }
                    }
                }, null);
                boolean ok = Db.applied(admin, t);
                Set<Long> found = new HashSet<>();
                long rows = 0;
                long wrong = 0;
                try (Statement s = admin.createStatement(); ResultSet r = s.executeQuery("select * from " + t)) {
                    while (r.next()) {
                        rows++;
                        int w = r.getInt("w");
                        int i = r.getInt("i");
                        found.add(w * 100000L + i);
                        if (r.getLong("shared" + (i / 10)) != w * 100000L + i || r.getLong("own_" + w + "_" + (i / 50)) != i || !("s" + (i % 13)).equals(r.getString("k"))) {
                            wrong++;
                        }
                    }
                }
                long missing = acked.stream().filter(k -> !found.contains(k)).count();
                System.out.println(t + " ILP acked=" + acked.size() + " rows=" + rows + " ackedButMissing=" + missing + " duplicated=" + (rows - found.size())
                        + " wrongValues=" + wrong + " applied=" + ok + " " + errors + Plain.brief(failures));
            }
        }
    }
}
