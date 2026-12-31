package se.deversity.asynctest.telemetry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a controlled round says about who ran when: it has to be what happened, whatever the seed (#2337). */
@Timeout(120)
class ControlledScheduleTurnsTest {

    private static final Pattern TURN = Pattern.compile(" +(\\d+)\\. (\\S+): (\\d+) points?, (.*)");

    /** One line of what the schedule printed. */
    private record Turn(int number, String thread, long points, String stop) { }

    /** What a round printed, and what its workers noted themselves: one entry per step, "a.before". */
    private record Round(ControlledSchedule.Summary summary, String text, List<String> steps) {

        List<Turn> turns() {
            List<Turn> turns = new ArrayList<>();
            for (String line : text.split("\\R")) {
                Matcher m = TURN.matcher(line);
                if (m.matches()) {
                    turns.add(new Turn(Integer.parseInt(m.group(1)), m.group(2), Long.parseLong(m.group(3)), m.group(4)));
                }
            }
            return turns;
        }

        /** {@return who ran, one entry for each stretch in which nobody else did} */
        List<String> whoRan() {
            List<String> who = new ArrayList<>();
            for (String step : steps) {
                String name = step.substring(0, step.indexOf('.'));
                if (who.isEmpty() || !who.get(who.size() - 1).equals(name)) {
                    who.add(name);
                }
            }
            return who;
        }
    }

    private interface Body {
        void run(List<String> steps, String name) throws Exception;
    }

    /** Runs a round of the bodies, named a, b, c and so on; the schedule lets only one of them touch {@code steps} at a time. */
    private static Round round(long seed, int depth, Body... bodies) throws Exception {
        ControlledSchedule schedule = ControlledSchedule.open(bodies.length, seed, depth);
        List<String> steps = Collections.synchronizedList(new ArrayList<>()); // an escaped worker writes beside the others
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < bodies.length; i++) {
            int slot = i;
            String name = String.valueOf((char) ('a' + i));
            workers.add(new Thread(() -> {
                try {
                    schedule.enter(slot);
                    try {
                        bodies[slot].run(steps, name);
                    } finally {
                        schedule.leave();
                    }
                } catch (Throwable e) { // NOPMD - rethrown on the test's thread
                    failed.set(e);
                }
            }, name));
        }
        try {
            workers.forEach(Thread::start);
            for (Thread worker : workers) {
                worker.join();
            }
        } finally {
            schedule.close();
        }
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
        return new Round(schedule.summary(), schedule.interleaving(), steps);
    }

    /**
     * A round no worker escaped, which is the only kind the turns are promised to be all of: on a loaded machine the watcher can
     * take a worker that got no processor for one that blocked (#1063).
     */
    private static Round exact(long seed, int depth, Body... bodies) throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            Round round = round(seed, depth, bodies);
            if (round.summary().escapes() == 0) {
                return round;
            }
        }
        throw new AssertionError("a worker escaped in each of 20 rounds of seed " + seed);
    }

    private static void before(List<String> steps, String name) {
        steps.add(name + ".before");
        ControlledSchedule.point();
    }

    private static void after(List<String> steps, String name) {
        steps.add(name + ".after");
        ControlledSchedule.point();
    }

    private static void twoSteps(List<String> steps, String name) {
        before(steps, name);
        after(steps, name);
        steps.add(name + ".end");
    }

    @Test
    @DisplayName("the turns are who ran, in order, for every seed, and their points and switches add up")
    void theTurnsAreWhatHappened() throws Exception {
        int cut = 0;
        for (long seed = 1; seed <= 300; seed++) {
            Round round = exact(seed, 3, ControlledScheduleTurnsTest::twoSteps, ControlledScheduleTurnsTest::twoSteps,
                    ControlledScheduleTurnsTest::twoSteps);
            List<Turn> turns = round.turns();
            String said = "seed " + seed + ": " + round.steps() + "\n" + round.text();

            assertEquals(round.whoRan(), turns.stream().map(Turn::thread).toList(), said);
            assertEquals(round.summary().switches(), turns.size() - 1, said);
            assertEquals(round.summary().steps(), turns.stream().mapToLong(Turn::points).sum(), said);
            for (int i = 0; i < turns.size(); i++) {
                assertEquals(i + 1, turns.get(i).number(), said);
            }
            cut += checkStops(round, turns, said);
        }
        assertTrue(cut > 50, "too few rounds with a worker stopped half way to say anything: " + cut);
    }

    /** Each turn ends where its worker's own notes end, and {@return how many were cut} the header counts them too. */
    private static int checkStops(Round round, List<Turn> turns, String said) {
        int cut = 0;
        int step = -1;
        for (Turn turn : turns) {
            do {
                step++;
            } while (step + 1 < round.steps().size() && round.steps().get(step + 1).startsWith(turn.thread() + "."));
            String last = round.steps().get(step);
            if (last.endsWith(".end")) {
                assertEquals("ran to its end", turn.stop(), said);
            } else {
                cut++;
                String method = last.substring(last.indexOf('.') + 1);
                assertTrue(turn.stop().matches("paused at ControlledScheduleTurnsTest\\." + method
                        + "\\(ControlledScheduleTurnsTest\\.java:\\d+\\)"), said);
            }
        }
        String middle = cut == 0 ? "none" : String.valueOf(cut);
        int switches = round.summary().switches();
        assertTrue(round.text().startsWith("[AsyncTest] How the round ran, one thread at a time (" + switches
                + (switches == 1 ? " switch, " : " switches, ") + middle + " in the middle of a thread's work):"), said);
        return cut;
    }

    @Test
    @DisplayName("a worker that finds a lock taken waited for it, and one that lets go without wanting it was paused")
    void aWaitForALock() throws Exception {
        int waited = 0;
        for (long seed = 1; seed <= 100; seed++) {
            ReentrantLock lock = new ReentrantLock();
            Body locking = (steps, name) -> {
                ControlledSchedule.acquiring(lock);
                lock.lock();
                ControlledSchedule.acquired(lock);
                before(steps, name);
                ControlledSchedule.released(lock);
                lock.unlock();
                steps.add(name + ".end");
            };
            Round round = exact(seed, 3, locking, locking);
            for (Turn turn : round.turns()) {
                if (turn.stop().startsWith("waited for a lock")) {
                    waited++;
                    assertTrue(turn.stop().startsWith("waited for a lock at ControlledScheduleTurnsTest."), round.text());
                    assertTrue(round.steps().get(0).startsWith(turn.thread().equals("a") ? "b." : "a."),
                            "the other one had the lock: " + round.steps() + round.text());
                }
            }
        }
        assertTrue(waited > 5, "too few waits to say anything: " + waited);
    }

    @Test
    @DisplayName("a worker that steps outside waited at a rendezvous, and one that sleeps left the schedule")
    void aRendezvousAndAnEscape() throws Exception {
        CyclicBarrier meeting = new CyclicBarrier(2);
        Body meets = (steps, name) -> {
            assertTrue(ControlledSchedule.stepOutside());
            meeting.await();
            ControlledSchedule.rejoin();
        };
        Round met = exact(7L, 1, meets, meets);
        List<Turn> turns = met.turns();
        assertEquals(4, turns.size(), met.text());
        for (int i = 0; i < 4; i++) {
            assertEquals(turns.get(i % 2).thread(), turns.get(i).thread(), met.text());
            assertTrue(turns.get(i).stop().startsWith(i < 2 ? "waited at a rendezvous at ControlledScheduleTurnsTest." : "ran to its end"),
                    met.text());
        }

        Round slept = round(7L, 1, (steps, name) -> Thread.sleep(200), (steps, name) -> Thread.sleep(200));
        assertTrue(slept.summary().escapes() > 0);
        assertTrue(slept.text().contains("0 points, left the schedule"), slept.text());
    }

    @Test
    @DisplayName("a worker that joins a thread it started waited for it")
    void aJoin() throws Exception {
        Round joined = exact(7L, 1, (steps, name) -> {
            Thread child = new Thread(ControlledSchedule::point, "child");
            ControlledSchedule.starting(child);
            child.start();
            ControlledSchedule.joining(child);
            child.join();
        });
        assertTrue(joined.text().contains("waited for a thread or task it had started at ControlledScheduleTurnsTest."), joined.text());
        assertTrue(joined.text().contains(" child: "), joined.text());
    }

    @Test
    @DisplayName("a round of many turns shows the first and the last, and counts the ones between")
    void aLongRound() throws Exception {
        Body body = (steps, name) -> {
            for (int i = 0; i < 400; i++) {
                before(steps, name);
            }
            steps.add(name + ".end");
        };
        Round round = null;
        for (long seed = 1; round == null || round.summary().switches() < 60; seed++) {
            round = exact(seed, 400, body, body, body);
        }
        List<Turn> turns = round.turns();
        List<String> who = round.whoRan();
        assertEquals(40, turns.size(), round.text());
        assertEquals(who.subList(0, 20), turns.subList(0, 20).stream().map(Turn::thread).toList());
        assertEquals(who.subList(who.size() - 20, who.size()), turns.subList(20, 40).stream().map(Turn::thread).toList());
        assertEquals(20, turns.get(19).number());
        assertEquals(who.size(), turns.get(39).number());
        assertTrue(round.text().contains("... " + (who.size() - 40) + " more"), round.text());
    }

    @Test
    @DisplayName("a round in which one worker ran alone has nothing to show")
    void oneTurn() throws Exception {
        assertNull(round(7L, 3, ControlledScheduleTurnsTest::twoSteps).text());
        ControlledSchedule never = ControlledSchedule.open(2, 7L);
        never.close();
        assertNull(never.interleaving(), "nobody came");
    }

    @Test
    @DisplayName("a round closed under its worker says who was running")
    void aRoundCutShort() throws Exception {
        AtomicReference<String> midway = new AtomicReference<>();
        ControlledSchedule schedule = ControlledSchedule.open(2, 7L, 1);
        Thread[] workers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            int slot = i;
            workers[i] = new Thread(() -> {
                schedule.enter(slot);
                if (schedule.summary().switches() == 1) {
                    schedule.close();
                    midway.set(schedule.interleaving());
                }
                schedule.leave();
            }, "w" + i);
            workers[i].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        assertTrue(midway.get().contains("  2. "), midway.get());
        assertTrue(midway.get().endsWith("0 points, was still running when the round closed"), midway.get());
    }
}
