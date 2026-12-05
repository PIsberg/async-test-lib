package com.example;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import quickfix.*;

/** A session with no connection: send() numbers and stores the message, reset() resets the store. */
public final class Sessions {
    private static final AtomicInteger NAMES = new AtomicInteger();

    public static Session create(String store) {
        try {
            String n = ProcessHandle.current().pid() + "y" + NAMES.incrementAndGet();
            var id = new SessionID("FIX.4.4", "A" + n, "B" + n);
            var s = new SessionSettings();
            s.setString(id, "ConnectionType", "initiator");
            s.setString(id, "NonStopSession", "Y");
            s.setString(id, "HeartBtInt", "30");
            s.setString(id, "UseDataDictionary", "N");
            s.setString(id, "FileStorePath", Files.createDirectories(Path.of("target", "stores", n)).toString());
            MessageStoreFactory factory = switch (store) {
                case "memory" -> new MemoryStoreFactory();
                case "file" -> new FileStoreFactory(s);
                case "cachedfile" -> new CachedFileStoreFactory(s);
                default -> throw new IllegalArgumentException(store);
            };
            LogFactory quiet = x -> new Log() {
                public void clear() {
                }

                public void onIncoming(String m) {
                }

                public void onOutgoing(String m) {
                }

                public void onEvent(String m) {
                }

                public void onErrorEvent(String m) {
                }
            };
            return new DefaultSessionFactory(new ApplicationAdapter(), factory, quiet).create(id, s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@return null when every number below the next one holds a message with that number, else what is wrong} */
    public static String check(Session session) {
        int next = session.getExpectedSenderNum();
        char soh = 1;
        int missing = 0, wrong = 0;
        String first = null;
        for (int k = 1; k < next; k++) {
            var one = new ArrayList<String>();
            try {
                session.getStore().get(k, k, one);
            } catch (Exception e) {
                return "number " + k + " cannot be read: " + e;
            }
            if (one.isEmpty()) missing++;
            else if (!one.get(0).startsWith("8=FIX") || !one.get(0).contains(soh + "34=" + k + soh)) {
                wrong++;
                if (first == null) first = "under " + k + ": " + one.get(0).replace(soh, (char) 124);
            }
        }
        return missing == 0 && wrong == 0 ? null : missing + " missing and " + wrong + " wrong of " + (next - 1) + (first == null ? "" : ", " + first);
    }
}
