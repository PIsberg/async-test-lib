package se.deversity.asynctest.agent;

import com.example.agentfixture.HandleAnswersBean;
import com.example.agentfixture.HandleAnswersBean.BoxedRead;
import com.example.agentfixture.HandleAnswersBean.BoxedStore;
import com.example.agentfixture.HandleAnswersBean.Count;
import com.example.agentfixture.HandleAnswersBean.Field;
import com.example.agentfixture.HandleAnswersBean.Replacing;
import com.example.agentfixture.HandleNumbersBean;
import com.example.agentfixture.HandleNumbersBean.Spelling;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A call that stores and answers orders its thread the same whatever the program makes of the answer, and only a
 * program that looks at the answer of a {@code getAndSet} has taken anything out with it.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class HandleAnswersWeavingTest {

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("an update or exchange of a number publishes, whatever type the program takes its answer as")
    void aNumberIsPublishedWhateverItsAnswerIsTakenAs() throws InterruptedException {
        List<Count> raced = new ArrayList<>();
        for (Count how : Count.values()) {
            if (races(bean -> bean.publish(how), HandleAnswersBean::bumpAfterCount, 2, ".data")) {
                raced.add(how);
            }
        }
        assertEquals(List.of(), raced, "the reader's volatile read returned what was stored");
    }

    @Test
    @DisplayName("a number or a flag orders its reader whatever the handle reaches and however the calls are spelled (#1317)")
    void aNumberOrdersWhereverItIsHeld() throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        for (Spelling how : Spelling.values()) {
            if (races(new HandleNumbersBean(), bean -> bean.publish(how), bean -> bean.bumpAfter(how), 2, ".data")) {
                wrong.add(how + " is reported although its reader comes after its writer");
            }
            if (!races(new HandleNumbersBean(), bean -> bean.publishNothing(how), bean -> bean.bumpAfter(how), 2, ".data")) {
                wrong.add(how + " is silent although nothing was published");
            }
        }
        assertEquals("", String.join("\n", wrong));
    }

    @Test
    @DisplayName("a number in a field of a boxed type orders every reader after every store, through the handle or directly")
    void aBoxedNumberOrdersEveryReader() throws InterruptedException {
        List<String> raced = new ArrayList<>();
        for (Field field : Field.values()) {
            for (BoxedStore store : BoxedStore.values()) {
                for (BoxedRead read : BoxedRead.values()) {
                    if (races(bean -> bean.publish(field, store), bean -> bean.bumpAfter(field, read), 2, ".data")) {
                        raced.add(field + " " + store + " " + read);
                    }
                }
            }
        }
        assertEquals("", String.join("\n", raced));
    }

    @Test
    @DisplayName("the side a one-sided swap of a boxed number does not name keeps its finding")
    void theOtherSideOfAOneSidedSwapOrdersNothing() throws InterruptedException {
        assertTrue(races(HandleAnswersBean::publishNothingWithAnAcquiringSwap,
                bean -> bean.bumpAfter(Field.INTEGER, BoxedRead.DIRECT), 2, ".data"), "an acquiring one publishes nothing");
        assertTrue(races(bean -> bean.publish(Field.INTEGER, BoxedStore.DIRECT),
                HandleAnswersBean::bumpAfterAReleasingSwap, 2, ".data"), "a releasing one reads nothing");
    }

    @Test
    @DisplayName("a handle that converts works as without the agent, also when a method named findVarHandle made it")
    void aConvertingHandleOfTheProgramsOwnMaking() {
        assertEquals("true 5 6 10", assertTimeoutPreemptively(Duration.ofSeconds(20), () -> new HandleAnswersBean().useAConvertingHandle()));
    }

    @Test
    @DisplayName("replacing an object without a look at the old one does not make the old one this thread's")
    void anObjectReplacedUnseenIsNotTaken() throws InterruptedException {
        List<Replacing> silent = new ArrayList<>();
        for (Replacing what : Replacing.values()) {
            if (!races(HandleAnswersBean::writeToTheOneInUse, bean -> bean.replaceAndWriteToTheOld(what), 2, ".count")) {
                silent.add(what);
            }
        }
        assertEquals(List.of(), silent, "the other thread still writes to the buffer it read before");
    }

    @Test
    @DisplayName("an object taken out with getAndSet is the taker's")
    void anObjectTakenOutIsTheTakers() throws InterruptedException {
        List<Replacing> raced = new ArrayList<>();
        for (Replacing what : Replacing.values()) {
            if (races(HandleAnswersBean::writeToTheOneInUse, bean -> bean.takeAndWriteToIt(what), 2, ".count")) {
                raced.add(what);
            }
        }
        assertEquals(List.of(), raced);
    }

    @Test
    @DisplayName("a getAndSet reads as a get does, so its thread comes after the store of what it found")
    void aGetAndSetAcquires() throws InterruptedException {
        List<String> raced = new ArrayList<>();
        for (Replacing where : Replacing.values()) {
            if (races(bean -> bean.publishABuffer(where), bean -> bean.bumpAfterTaking(where), 2, ".data")) {
                raced.add(where + " taken");
            }
            if (races(bean -> bean.publishNoBuffer(where), bean -> bean.bumpAfterTaking(where), 2, ".data")) {
                raced.add(where + " found empty");
            }
            if (races(bean -> bean.publishABuffer(where), bean -> bean.bumpAfterReplacing(where), 2, ".data")) {
                raced.add(where + " replaced unseen");
            }
        }
        assertEquals("", String.join("\n", raced));
    }

    /** Runs the writer to completion, then the reader, on two workers the model does not order. */
    private static boolean races(Consumer<HandleAnswersBean> writer, ToIntFunction<HandleAnswersBean> reader, int expected,
                                 String field) throws InterruptedException {
        return races(new HandleAnswersBean(), writer, reader, expected, field);
    }

    private static <T> boolean races(T bean, Consumer<T> writer, ToIntFunction<T> reader, int expected, String field)
            throws InterruptedException {
        int[] result = new int[1];
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            CountDownLatch written = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    writer.accept(bean);
                } finally {
                    written.countDown();
                    done.countDown();
                }
            }, "answer-writer").start();
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    assertTrue(written.await(10, TimeUnit.SECONDS), "the writer never finished");
                    result[0] = reader.applyAsInt(bean);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "answer-reader").start();
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        assertEquals(expected, result[0], "the reader saw what was stored and updated, or nothing was measured");
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream().anyMatch(f -> f.contains(field));
    }
}
