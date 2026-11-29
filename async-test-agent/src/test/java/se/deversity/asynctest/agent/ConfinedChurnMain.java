package se.deversity.asynctest.agent;

import com.example.agentfixture.ConfinedChurn;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;

/**
 * Child entry point for {@link ConfinedChurnRetentionTest}: attaches the agent and runs the churn
 * body on a heap the test chose, then prints {@link #MARKER}. Not a test class, so no runner
 * discovers it.
 */
public final class ConfinedChurnMain {

    /** Printed once every round has run. */
    static final String MARKER = "confined-churn-completed";

    private ConfinedChurnMain() {
    }

    public static void main(String[] args) throws Throwable {
        int rounds = Integer.parseInt(args[0]);
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(6).invocations(rounds).detectAll(true)
                .timeoutMs(600_000).licenseMockMode(true).build(), () -> ConfinedChurn.churn(2000));
        System.out.println(MARKER);
    }
}
