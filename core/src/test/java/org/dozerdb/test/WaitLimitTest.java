/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** {@link WaitLimit#until} against a clock the test moves: no test here waits in real time. */
class WaitLimitTest {
    // Not a wait limit: the limit given to the code under test, on a clock that the test moves.
    private static final Duration LIMIT = Duration.ofSeconds(120);

    /** A clock that moves only when the wait pauses. */
    private static final class Clock {
        long nanos = 5_000_000_000L;
        int pauses;
        final List<Long> lengths = new ArrayList<>();

        void pause(long millis) {
            pauses++;
            lengths.add(millis);
            nanos += Duration.ofMillis(millis).toNanos();
        }
    }

    private static String errorOutputOf(Runnable action) {
        var captured = new ByteArrayOutputStream();
        var original = System.err;
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    void returnsAsSoonAsTheConditionHoldsWithoutPausingOrReporting() {
        var clock = new Clock();
        var dumps = new AtomicInteger();
        String output = errorOutputOf(() -> WaitLimit.until(
                "the answer is there",
                () -> true,
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "dump-" + dumps.incrementAndGet()));
        assertEquals(0, clock.pauses);
        assertEquals(0, dumps.get());
        assertEquals("", output);
    }

    @Test
    void looksAgainUntilTheConditionHolds() {
        var clock = new Clock();
        var looks = new AtomicInteger();
        WaitLimit.until(
                "the third look succeeds",
                () -> looks.incrementAndGet() == 3,
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused");
        assertEquals(3, looks.get());
        assertEquals(2, clock.pauses);
    }

    @Test
    void failsAtTheLimitWithTheDescriptionAndTheDump() {
        var clock = new Clock();
        var failure = assertThrows(
                AssertionError.class,
                () -> WaitLimit.until(
                        "the log names the login",
                        () -> false,
                        LIMIT,
                        () -> clock.nanos,
                        clock::pause,
                        () -> "stall-1-1-1.txt"));
        assertEquals(
                "Timed out after PT2M waiting until the log names the login; thread dump: stall-1-1-1.txt",
                failure.getMessage());
        // The condition was looked at for the whole limit, not given up on early.
        assertEquals(5_000_000_000L + LIMIT.toNanos(), clock.nanos, "the last look is at the limit itself");
        assertTrue(clock.pauses >= LIMIT.toMillis() / 50, clock.pauses + " pauses");
    }

    @Test
    void thePausesBetweenLooksGrowToFiftyMilliseconds() {
        var clock = new Clock();
        var looks = new AtomicInteger();
        WaitLimit.until(
                "the seventh look succeeds",
                () -> looks.incrementAndGet() == 7,
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused");
        assertEquals(List.of(10L, 20L, 40L, 50L, 50L, 50L), clock.lengths);
    }

    @Test
    void theLastPauseEndsAtTheLimitWhereTheConditionIsLookedAtOnceMore() {
        var clock = new Clock();
        errorOutputOf(() -> WaitLimit.until(
                "it holds only at the limit",
                () -> clock.nanos - 5_000_000_000L >= Duration.ofMillis(101).toNanos(),
                Duration.ofMillis(101),
                () -> clock.nanos,
                clock::pause,
                () -> "unused"));
        assertEquals(List.of(10L, 20L, 40L, 31L), clock.lengths);
    }

    @Test
    void aWaitThatUsedOverAQuarterOfTheLimitIsReported() {
        var clock = new Clock();
        String output = errorOutputOf(() -> WaitLimit.until(
                "the archive exists",
                () -> clock.nanos - 5_000_000_000L >= Duration.ofSeconds(31).toNanos(),
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused"));
        assertEquals("[wait] the archive exists held after 31 s of PT2M" + System.lineSeparator(), output);
    }

    @Test
    void aWaitWithinAQuarterOfTheLimitIsNotReported() {
        var clock = new Clock();
        String output = errorOutputOf(() -> WaitLimit.until(
                "the archive exists",
                () -> clock.nanos - 5_000_000_000L >= Duration.ofSeconds(29).toNanos(),
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused"));
        assertEquals("", output);
    }

    /**
     * The report is for more than a quarter, not for a quarter: the successful look is at exactly a quarter of the
     * limit, set on the clock by the look itself so that the pauses' lengths do not decide the instant.
     */
    @Test
    void aWaitOfExactlyAQuarterOfTheLimitIsNotReported() {
        var clock = new Clock();
        long started = clock.nanos;
        var looks = new AtomicInteger();
        String output = errorOutputOf(() -> WaitLimit.until(
                "the archive exists",
                () -> {
                    if (looks.incrementAndGet() < 2) return false;
                    clock.nanos = started + LIMIT.dividedBy(4).toNanos();
                    return true;
                },
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused"));
        assertEquals(2, looks.get());
        assertEquals(started + Duration.ofSeconds(30).toNanos(), clock.nanos);
        assertEquals("", output);
    }

    @Test
    void aFailureOfTheConditionEndsTheWaitAsItself() {
        var clock = new Clock();
        var unreadable = new IOException("the log cannot be read");
        var thrown = assertThrows(
                IOException.class,
                () -> WaitLimit.until(
                        "the log names the login",
                        () -> {
                            throw unreadable;
                        },
                        LIMIT,
                        () -> clock.nanos,
                        clock::pause,
                        () -> "unused"));
        assertSame(unreadable, thrown);
        assertEquals(0, clock.pauses);
    }

    @Test
    void theFailureAtTheLimitAddsWhatWasFoundInstead() {
        var clock = new Clock();
        var looks = new AtomicInteger();
        var failure = assertThrows(
                AssertionError.class,
                () -> WaitLimit.until(
                        "the database is online",
                        () -> {
                            looks.incrementAndGet();
                            return false;
                        },
                        () -> "found after " + looks.get() + " looks: offline",
                        LIMIT,
                        () -> clock.nanos,
                        clock::pause,
                        () -> "stall-1-1-1.txt"));
        assertEquals(
                "Timed out after PT2M waiting until the database is online; thread dump: stall-1-1-1.txt; found after "
                        + looks.get() + " looks: offline",
                failure.getMessage());
    }

    @Test
    void whatWasFoundIsNotAskedForWhileTheWaitGoesOn() {
        var clock = new Clock();
        var looks = new AtomicInteger();
        var asked = new AtomicInteger();
        WaitLimit.until(
                "the third look succeeds",
                () -> looks.incrementAndGet() == 3,
                () -> "asked " + asked.incrementAndGet(),
                LIMIT,
                () -> clock.nanos,
                clock::pause,
                () -> "unused");
        assertEquals(0, asked.get());
    }
}
