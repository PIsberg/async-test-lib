import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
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

/**
 * Agent-free, library-free repro (Spring Security only). maximumSessions = 1 with
 * exceptionIfMaximumExceeded; N simultaneous logins of one user, per user. Counts live sessions.
 * Run: java -cp <spring-security-web, -core, spring-core, spring-web, spring-context, spring-beans,
 * spring-test, jakarta.servlet-api, commons-logging, micrometer jars> ConcurrentLogins.java
 */
public class ConcurrentLogins {
    public static void main(String[] args) throws Exception {
        for (int threads : new int[] {2, 6}) {
            SessionRegistryImpl registry = new SessionRegistryImpl();
            ConcurrentSessionControlAuthenticationStrategy limit = new ConcurrentSessionControlAuthenticationStrategy(registry);
            limit.setMaximumSessions(1);
            limit.setExceptionIfMaximumExceeded(true);
            var strategy = new CompositeSessionAuthenticationStrategy(List.of(limit, new RegisterSessionAuthenticationStrategy(registry)));
            int users = 1000;
            int over = 0;
            int worst = 0;
            for (int u = 0; u < users; u++) {
                User user = new User("user-" + u, "x", new ArrayList<>());
                CyclicBarrier start = new CyclicBarrier(threads);
                List<Thread> all = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    MockHttpServletRequest request = new MockHttpServletRequest();
                    request.setSession(new MockHttpSession(null, "sid-" + u + "-" + t));
                    Thread thread = new Thread(() -> {
                        try {
                            start.await();
                            strategy.onAuthentication(new TestingAuthenticationToken(user, "x", "ROLE_USER"), request, new MockHttpServletResponse());
                        } catch (SessionAuthenticationException refused) {
                            // the limit held for this login
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    all.add(thread);
                    thread.start();
                }
                for (Thread thread : all) thread.join();
                int live = registry.getAllSessions(user, false).size();
                if (live > 1) over++;
                worst = Math.max(worst, live);
            }
            System.out.println(threads + " simultaneous logins: " + over + " of " + users + " users over maximumSessions=1, most live sessions " + worst);
        }
    }
}
