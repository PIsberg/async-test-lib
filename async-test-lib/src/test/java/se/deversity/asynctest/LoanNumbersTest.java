package se.deversity.asynctest;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pins that a loan's number is its own and comes back after what ran inside it (#2280). */
class LoanNumbersTest {

    @Test
    void anInnerLoanGivesTheOuterItsNumberBack() {
        LoanNumbers.begin(true);
        long outer = LoanNumbers.current();
        LoanNumbers.begin(true);
        assertNotEquals(outer, LoanNumbers.current(), "work run inside is told apart");
        LoanNumbers.end();
        assertEquals(outer, LoanNumbers.current(), "the outer work goes on under its own number");
        LoanNumbers.end();
        assertEquals(0L, LoanNumbers.current(), "nothing is lent any more");
    }

    @Test
    void noNumberIsGivenTwiceHoweverDeepTheNesting() {
        Set<Long> given = new HashSet<>();
        for (int round = 0; round < 2; round++) {
            for (int i = 0; i < 10; i++) {
                LoanNumbers.begin(true);
                assertTrue(LoanNumbers.current() < 0, "a loan's number is no task's id");
                assertTrue(given.add(LoanNumbers.current()), "a later loan would pass for an earlier one");
            }
            for (int i = 0; i < 10; i++) {
                LoanNumbers.end();
            }
            assertEquals(0L, LoanNumbers.current());
        }
    }

    @Test
    void workThatWasNotLentKeepsTheNumber() {
        LoanNumbers.begin(true);
        long outer = LoanNumbers.current();
        LoanNumbers.begin(false);
        assertEquals(outer, LoanNumbers.current());
        LoanNumbers.end();
        assertEquals(outer, LoanNumbers.current());
        LoanNumbers.end();
        LoanNumbers.end();
        assertEquals(0L, LoanNumbers.current(), "an end too many changes nothing");
    }
}
