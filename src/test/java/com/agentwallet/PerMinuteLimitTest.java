package com.agentwallet;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PerMinuteLimitTest {

    @Test
    void limitsEachKeyWithinAMinuteAndFreesUpAfterIt() {
        var limit = new PerMinuteLimit(2);
        assertTrue(limit.allow("1.2.3.4", 0));
        assertTrue(limit.allow("1.2.3.4", 1_000));
        assertFalse(limit.allow("1.2.3.4", 2_000), "third call inside the minute");
        assertTrue(limit.allow("5.6.7.8", 2_000), "other visitors have their own limit");
        assertTrue(limit.allow("1.2.3.4", 60_001), "the first call has aged out");
        assertFalse(limit.allow("1.2.3.4", 60_002));
        assertTrue(new PerMinuteLimit(0).allow("1.2.3.4", 0), "0 turns the limit off");
    }
}
