package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.ConcurrentSessionControlAuthenticationStrategy;
import org.springframework.security.web.authentication.session.RegisterSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import se.deversity.asynctest.AsyncTest;

/**
 * maximumSessions = 1 with exceptionIfMaximumExceeded, wired as the session management
 * configuration wires it: six simultaneous logins of one user leave at most one live session.
 */
class MaxSessionsProbeTest {
    static final int THREADS = 6;
    final SessionRegistryImpl registry = new SessionRegistryImpl();
    final CompositeSessionAuthenticationStrategy strategy;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger refused = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    MaxSessionsProbeTest() {
        ConcurrentSessionControlAuthenticationStrategy limit = new ConcurrentSessionControlAuthenticationStrategy(registry);
        limit.setMaximumSessions(1);
        limit.setExceptionIfMaximumExceeded(true);
        strategy = new CompositeSessionAuthenticationStrategy(List.of(limit, new RegisterSessionAuthenticationStrategy(registry)));
    }

    @AfterEach
    void check() {
        int users = 0;
        int over = 0;
        int worst = 0;
        for (Object principal : registry.getAllPrincipals()) {
            users++;
            int live = registry.getAllSessions(principal, false).size();
            if (live > 1) over++;
            worst = Math.max(worst, live);
        }
        System.out.println("PROBE bodies=" + bodies + " refused=" + refused + " errors=" + errors + " users=" + users + " usersOverLimit=" + over + " mostSessions=" + worst);
        assertEquals(0, errors.get(), "a login threw something other than a refusal");
        assertEquals(0, over, "a user holds more live sessions than maximumSessions");
    }

    @AsyncTest(threads = THREADS, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.getAndIncrement();
        // one user per round: the barrier keeps a round's six logins together
        User user = new User("user-" + (n / THREADS), "x", new ArrayList<>());
        Authentication auth = new TestingAuthenticationToken(user, "x", "ROLE_USER");
        MockHttpServletRequest request = new MockHttpServletRequest();
        // spring-test numbers mock sessions with an unsynchronised static counter, so name them here
        request.setSession(new MockHttpSession(null, "sid-" + n));
        try {
            strategy.onAuthentication(auth, request, new MockHttpServletResponse());
        } catch (SessionAuthenticationException expected) {
            refused.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
