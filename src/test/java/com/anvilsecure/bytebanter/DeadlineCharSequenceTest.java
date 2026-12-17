package com.anvilsecure.bytebanter;

import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeadlineCharSequenceTest {

    @Test
    void normalMatchIsUnaffected() {
        Matcher m = Pattern.compile("\"answer\":\"([^\"]*)\"")
                .matcher(DeadlineCharSequence.of("{\"answer\":\"hello\"}", 2000));
        assertTrue(m.find());
        assertEquals("hello", m.group(1));
    }

    @Test
    void catastrophicBacktrackingIsAbortedWithinBudget() {
        // (.*a){25}x against a run of 'a's with no 'x' backtracks polynomially to an enormous
        // degree (JDK 9+ memoization does not help here); without the deadline it runs for ages.
        // (The classic (a+)+$ is no longer a useful test: modern JDKs memoize it.)
        String input = "a".repeat(60);
        long start = System.nanoTime();
        assertThrows(DeadlineCharSequence.DeadlineExceededException.class,
                () -> Pattern.compile("(.*a){25}x").matcher(DeadlineCharSequence.of(input, 200)).find());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 2000, "aborted after " + elapsedMs + " ms");
    }
}
