package com.example.corpus;

// caught-by #1890: INVARIANT live sessions of the round user after a rendezvous

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.ConcurrentSessionControlAuthenticationStrategy;
import org.springframework.security.web.authentication.session.RegisterSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationException;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Security 7.2.0: {@code maximumSessions = 1} with {@code exceptionIfMaximumExceeded} is
 * bypassed by simultaneous logins of one user; the session control strategy counts the user's
 * sessions and the registry adds the new one in separate steps, so several logins all see none
 * and all register (async-findings report 46, #1890; upstream spring-security#18155).
 *
 * <p>No detector names it; the invariant does. Every worker of a round logs the same user in at
 * once, wired as the session management configuration wires it, and after a rendezvous the user
 * may hold at most one live session. The twin makes the same logins one at a time under a lock.
 */
class SpringSecurityLibraryDefectTest {

    private static void logins(boolean serialized) throws Throwable {
        int threads = 6;
        SessionRegistryImpl registry = new SessionRegistryImpl();
        ConcurrentSessionControlAuthenticationStrategy limit = new ConcurrentSessionControlAuthenticationStrategy(registry);
        limit.setMaximumSessions(1);
        limit.setExceptionIfMaximumExceeded(true);
        CompositeSessionAuthenticationStrategy strategy = new CompositeSessionAuthenticationStrategy(
                List.of(limit, new RegisterSessionAuthenticationStrategy(registry)));
        AtomicInteger bodies = new AtomicInteger();
        Lock lock = new ReentrantLock();
        AsyncTestRunner.run(config(threads, serialized ? 10 : 50).build(), () -> {
            int n = bodies.getAndIncrement();
            User user = new User("user-" + (n / threads), "x", List.of()); // one user per round
            MockHttpServletRequest request = new MockHttpServletRequest();
            // MockHttpSession numbers its ids with an unsynchronized static counter, so name them here
            request.setSession(new MockHttpSession(null, "sid-" + n));
            if (serialized) {
                lock.lock();
            }
            try {
                strategy.onAuthentication(new TestingAuthenticationToken(user, "x", "ROLE_USER"), request,
                        new MockHttpServletResponse());
            } catch (SessionAuthenticationException refused) {
                // the limit held for this login
            } finally {
                if (serialized) {
                    lock.unlock();
                }
            }
            AsyncTestContext.rendezvous(); // every login of the round has been decided
            int live = registry.getAllSessions(user, false).size();
            assertTrue(live <= 1, user.getUsername() + " holds " + live + " sessions with maximumSessions = 1");
            if (serialized) {
                assertEquals(1, live, "one at a time, the first login of the round must be let in");
            }
        });
    }

    @Test
    void simultaneousLoginsExceedTheSessionLimit() {
        Throwable thrown = assertThrows(Throwable.class, () -> logins(false));
        assertTrue(causeChain(thrown).contains("sessions with maximumSessions = 1"), causeChain(thrown));
    }

    @Test
    void oneLoginAtATimeKeepsTheLimit() throws Throwable {
        logins(true);
    }
}
