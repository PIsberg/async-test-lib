package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionPool;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.ldap.sdk.extensions.WhoAmIExtendedRequest;
import com.unboundid.ldap.sdk.extensions.WhoAmIExtendedResult;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * A shared pool and a shared connection against an in-memory directory: every search returns the
 * asked-for entry, a wrong password is refused, and no pooled connection keeps a user's identity.
 */
class LdapPoolProbeTest {
    static final int USERS = 32;
    static final InMemoryDirectoryServer DS;
    static final LDAPConnectionPool POOL;
    static final LDAPConnection SHARED;

    static {
        try {
            InMemoryDirectoryServerConfig c = new InMemoryDirectoryServerConfig("dc=example,dc=com");
            c.setSchema(null);
            DS = new InMemoryDirectoryServer(c);
            DS.add("dn: dc=example,dc=com", "objectClass: domain", "dc: example");
            for (int i = 0; i < USERS; i++) {
                DS.add("dn: uid=u" + i + ",dc=example,dc=com", "objectClass: inetOrgPerson", "uid: u" + i,
                        "cn: U" + i, "sn: S" + i, "userPassword: pw-" + i);
            }
            DS.startListening();
            POOL = new LDAPConnectionPool(new LDAPConnection("localhost", DS.getListenPort()), 3);
            SHARED = new LDAPConnection("localhost", DS.getListenPort());
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger admitted = new AtomicInteger();
    final AtomicInteger bled = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " admitted=" + admitted + " identityKept=" + bled + " errors=" + errors);
        assertEquals(0, errors.get(), "an LDAP call threw");
        assertEquals(0, wrong.get(), "a search returned another entry");
        assertEquals(0, admitted.get(), "a wrong password bound");
        assertEquals(0, bled.get(), "a pooled connection kept a user's identity");
    }

    @AfterAll
    static void stop() throws InterruptedException {
        System.out.println("PROBE pool " + POOL.getConnectionPoolStatistics().getNumSuccessfulConnectionAttempts() + " connections created; readers alive before close " + readers());
        POOL.close();
        SHARED.close();
        Thread.sleep(2_000);
        System.out.println("PROBE readers alive after close " + readers());
        DS.shutDown(true);
    }

    static long readers() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("Connection reader")).count();
    }

    static boolean own(SearchResult r, int u) {
        return r.getEntryCount() == 1 && ("u" + u).equals(r.getSearchEntries().get(0).getAttributeValue("uid"));
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        int u = n % USERS;
        String dn = "uid=u" + u + ",dc=example,dc=com";
        try {
            if (!own(POOL.search("dc=example,dc=com", SearchScope.SUB, "(uid=u" + u + ")"), u)) wrong.incrementAndGet();
            if (!own(SHARED.search("dc=example,dc=com", SearchScope.SUB, "(uid=u" + u + ")"), u)) wrong.incrementAndGet();
            if (POOL.bindAndRevertAuthentication(new SimpleBindRequest(dn, "pw-" + u)).getResultCode() != ResultCode.SUCCESS) wrong.incrementAndGet();
            try {
                POOL.bindAndRevertAuthentication(new SimpleBindRequest(dn, "pw-" + (u + 1)));
                admitted.incrementAndGet();
            } catch (LDAPException e) {
                if (e.getResultCode() != ResultCode.INVALID_CREDENTIALS) throw e;
            }
            WhoAmIExtendedResult who = (WhoAmIExtendedResult) POOL.processExtendedOperation(new WhoAmIExtendedRequest());
            String id = who.getAuthorizationID();
            if (id != null && id.contains("uid=")) bled.incrementAndGet();
        } catch (Throwable e) {
            if (errors.incrementAndGet() < 4) e.printStackTrace(System.out);
        }
    }
}
