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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link Rerun} against a clock the test moves: no test here waits in real time. Its {@code [fixture]} lines are
 * captured, so that each such line of a build log is a real rerun and can be counted.
 */
class RerunTest {
    // Not a wait limit: the limit given to the code under test, on a clock that the test moves.
    private static final Duration LIMIT = Duration.ofSeconds(120);

    private final ByteArrayOutputStream errorOutput = new ByteArrayOutputStream();
    private PrintStream originalError;

    @BeforeEach
    void captureErrorOutput() {
        originalError = System.err;
        System.setErr(new PrintStream(errorOutput, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void restoreErrorOutput() {
        System.setErr(originalError);
    }

    private List<String> rerunLines() {
        return errorOutput.toString(StandardCharsets.UTF_8).lines().toList();
    }

    private Instant now = Instant.parse("2026-11-20T12:00:00Z");

    private Instant now() {
        return now;
    }

    private void pass(Duration time) {
        now = now.plus(time);
    }

    private static List<Duration> seconds(long... values) {
        var durations = new ArrayList<Duration>();
        for (long value : values) durations.add(Duration.ofSeconds(value));
        return durations;
    }

    @Test
    void aScenarioThatMeetsItsWindowRunsOnce() throws Exception {
        var lifetimes = new ArrayList<Duration>();
        Rerun.withLifetime(
                "admitted before expiry",
                Duration.ofSeconds(8),
                attempt -> {
                    lifetimes.add(attempt.lifetime());
                    assertEquals(1, attempt.number());
                    var window = attempt.before(now.plus(attempt.lifetime()), "the write was staged after expiry");
                    pass(Duration.ofSeconds(7));
                    window.met();
                },
                LIMIT,
                this::now);
        assertEquals(seconds(8), lifetimes);
    }

    @Test
    void aMissedWindowRunsTheScenarioAgainWithTwiceTheLifetime() throws Exception {
        var lifetimes = new ArrayList<Duration>();
        var numbers = new ArrayList<Integer>();
        Rerun.withLifetime(
                "admitted before expiry",
                Duration.ofSeconds(8),
                attempt -> {
                    lifetimes.add(attempt.lifetime());
                    numbers.add(attempt.number());
                    var window = attempt.before(now.plus(attempt.lifetime()), "the write was staged after expiry");
                    // The host needs 20 s for the step: only the third lifetime holds it.
                    pass(Duration.ofSeconds(20));
                    window.met();
                },
                LIMIT,
                this::now);
        assertEquals(seconds(8, 16, 32), lifetimes);
        assertEquals(List.of(1, 2, 3), numbers);
    }

    @Test
    void theLifetimeNeverExceedsTheLimitAndAMissThereFailsAsAFixtureMiss() {
        var lifetimes = new ArrayList<Duration>();
        var failure = assertThrows(
                Rerun.FixtureMiss.class,
                () -> Rerun.withLifetime(
                        "admitted before expiry",
                        Duration.ofSeconds(8),
                        attempt -> {
                            lifetimes.add(attempt.lifetime());
                            var window =
                                    attempt.before(now.plus(attempt.lifetime()), "the write was staged after expiry");
                            pass(Duration.ofSeconds(500));
                            window.met();
                        },
                        LIMIT,
                        this::now));
        assertEquals(seconds(8, 16, 32, 64, 120), lifetimes);
        assertEquals(
                "Missed in every attempt: admitted before expiry: the write was staged after expiry in each of 5"
                        + " attempts, the last with a lifetime of PT2M (the wait limit). Either the host stalled every"
                        + " time, or the product itself takes that long: a defect.",
                failure.getMessage());
        assertEquals(
                "the write was staged after expiry",
                assertInstanceOf(Rerun.FixtureMiss.class, failure.getCause()).getMessage());
    }

    @Test
    void aFailureInsideAnOpenWindowIsTheProductsAndIsNotRetried() {
        var attempts = new ArrayList<Integer>();
        var verdict = new AssertionError("a denial renewed the token");
        var thrown = assertThrows(
                AssertionError.class,
                () -> Rerun.withLifetime(
                        "renewal",
                        Duration.ofSeconds(8),
                        attempt -> {
                            attempts.add(attempt.number());
                            attempt.before(now.plus(attempt.lifetime()), "the denial came after expiry");
                            pass(Duration.ofSeconds(2));
                            throw verdict;
                        },
                        LIMIT,
                        this::now));
        assertSame(verdict, thrown);
        assertEquals(List.of(1), attempts);
    }

    @Test
    void aFailureAfterTheWindowsInstantPassedIsAMissAndIsRetried() throws Exception {
        var attempts = new ArrayList<Integer>();
        Rerun.withLifetime(
                "renewal",
                Duration.ofSeconds(8),
                attempt -> {
                    attempts.add(attempt.number());
                    var window = attempt.before(now.plus(attempt.lifetime()), "the denial came after expiry");
                    pass(Duration.ofSeconds(10));
                    // The token expired under the step: its failure says nothing about the product.
                    if (!window.open()) throw new IllegalStateException("token expired");
                    window.met();
                },
                LIMIT,
                this::now);
        assertEquals(List.of(1, 2), attempts);
    }

    @Test
    void aFailureAfterTheWindowWasMetIsTheProductsHoweverLateItComes() {
        var attempts = new ArrayList<Integer>();
        var verdict = new AssertionError("the expired transaction committed");
        var thrown = assertThrows(
                AssertionError.class,
                () -> Rerun.withLifetime(
                        "expiry",
                        Duration.ofSeconds(8),
                        attempt -> {
                            attempts.add(attempt.number());
                            var window = attempt.before(now.plus(attempt.lifetime()), "staged after expiry");
                            pass(Duration.ofSeconds(1));
                            window.met();
                            pass(Duration.ofSeconds(30));
                            throw verdict;
                        },
                        LIMIT,
                        this::now));
        assertSame(verdict, thrown);
        assertEquals(List.of(1), attempts);
    }

    @Test
    void aWindowTheScenarioNeverReportedIsJudgedWhenTheScenarioEnds() throws Exception {
        var attempts = new ArrayList<Integer>();
        Rerun.withLifetime(
                "expiry",
                Duration.ofSeconds(8),
                attempt -> {
                    attempts.add(attempt.number());
                    attempt.before(now.plus(attempt.lifetime()), "ended after expiry");
                    pass(Duration.ofSeconds(12));
                },
                LIMIT,
                this::now);
        assertEquals(List.of(1, 2), attempts);
    }

    @Test
    void aFirstLifetimeAboveTheLimitIsTheLimit() throws Exception {
        var lifetimes = new ArrayList<Duration>();
        Rerun.withLifetime(
                "expiry", Duration.ofSeconds(600), attempt -> lifetimes.add(attempt.lifetime()), LIMIT, this::now);
        assertEquals(seconds(120), lifetimes);
    }

    @Test
    void theSameScenarioRunsAgainAfterAMissOfABoundTheTestCannotLengthen() throws Exception {
        var attempts = new ArrayList<Integer>();
        Rerun.onFixtureMiss(
                "the login waits for the held fetch",
                attempt -> {
                    attempts.add(attempt.number());
                    var window = attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                    // The host stalls for 9 s in the first two attempts.
                    pass(Duration.ofSeconds(attempt.number() < 3 ? 9 : 1));
                    window.met();
                },
                LIMIT,
                this::now);
        assertEquals(List.of(1, 2, 3), attempts);
    }

    @Test
    void aScenarioThatMissesUntilTheLimitFailsAsAFixtureMiss() {
        var attempts = new ArrayList<Integer>();
        var failure = assertThrows(
                Rerun.FixtureMiss.class,
                () -> Rerun.onFixtureMiss(
                        "the login waits for the held fetch",
                        attempt -> {
                            attempts.add(attempt.number());
                            var window =
                                    attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                            pass(Duration.ofSeconds(50));
                            window.met();
                        },
                        LIMIT,
                        this::now));
        assertEquals(List.of(1, 2, 3), attempts);
        assertTrue(
                failure.getMessage()
                        .equals("Missed in every attempt: the login waits for the held fetch: the request deadline"
                                + " passed under the hold in each of 3 attempts within PT2M (the wait limit). Either"
                                + " the host stalled every time, or the product itself takes that long: a defect."),
                failure.getMessage());
    }

    @Test
    void aResultThatIsLateInEveryAttemptFailsWithoutAnyFailureOfItsOwn() {
        var attempts = new ArrayList<Integer>();
        var failure = assertThrows(
                Rerun.FixtureMiss.class,
                () -> Rerun.onFixtureMiss(
                        "a refusal within the request deadline",
                        attempt -> {
                            attempts.add(attempt.number());
                            var held = attempt.within(Duration.ofSeconds(5), "the fetch was not held");
                            var inTime = attempt.within(Duration.ofSeconds(6), "the refusal was late");
                            pass(Duration.ofSeconds(1));
                            held.check();
                            held.end();
                            // The right answer, always too late: ten seconds, as a missed request deadline gives.
                            pass(Duration.ofSeconds(9));
                            inTime.met();
                        },
                        LIMIT,
                        this::now));
        assertEquals(12, attempts.size());
        assertTrue(failure.getMessage().contains("the refusal was late in each of 12 attempts"), failure.getMessage());
        assertEquals(11, rerunLines().size());
    }

    @Test
    void theFinalMissOfABoundKeepsTheFailureOfTheLastAttempt() {
        var timeout = new AssertionError("Timed out waiting until 1 logins wait; thread dump: stall-1-1-1.txt");
        var failure = assertThrows(
                Rerun.FixtureMiss.class,
                () -> Rerun.onFixtureMiss(
                        "the login waits for the held fetch",
                        attempt -> {
                            attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                            pass(Duration.ofSeconds(120));
                            throw timeout;
                        },
                        LIMIT,
                        this::now));
        assertTrue(failure.getCause() instanceof Rerun.FixtureMiss, "the last attempt's miss is not the cause");
        assertEquals(1, failure.getCause().getSuppressed().length);
        assertSame(timeout, failure.getCause().getSuppressed()[0]);
    }

    @Test
    void theFinalMissOfALifetimeKeepsTheFailureOfTheLastAttempt() {
        var refused = new IllegalStateException("token expired");
        var failure = assertThrows(
                Rerun.FixtureMiss.class,
                () -> Rerun.withLifetime(
                        "renewal",
                        Duration.ofSeconds(120),
                        attempt -> {
                            attempt.before(now.plus(attempt.lifetime()), "the denial came after expiry");
                            pass(Duration.ofSeconds(130));
                            throw refused;
                        },
                        LIMIT,
                        this::now));
        assertTrue(failure.getCause() instanceof Rerun.FixtureMiss, "the last attempt's miss is not the cause");
        assertEquals(1, failure.getCause().getSuppressed().length);
        assertSame(refused, failure.getCause().getSuppressed()[0]);
    }

    @Test
    void eachRerunIsOneLineThatNamesTheFailureItHid() throws Exception {
        Rerun.onFixtureMiss(
                "the login waits",
                attempt -> {
                    attempt.within(Duration.ofSeconds(5), "the deadline passed");
                    if (attempt.number() > 1) return;
                    pass(Duration.ofSeconds(9));
                    throw new AssertionError("Timed out\nwith a dump");
                },
                LIMIT,
                this::now);
        Rerun.withLifetime(
                "renewal",
                Duration.ofSeconds(8),
                attempt -> {
                    var window = attempt.before(now.plus(attempt.lifetime()), "the denial came after expiry");
                    if (attempt.number() > 1) return;
                    pass(Duration.ofSeconds(9));
                    window.met();
                },
                LIMIT,
                this::now);
        assertEquals(
                List.of(
                        "[fixture] the login waits: the deadline passed; running again; the attempt failed with"
                                + " java.lang.AssertionError: Timed out with a dump",
                        "[fixture] renewal: the denial came after expiry with a lifetime of PT8S; running again with"
                                + " PT16S"),
                rerunLines());
    }

    @Test
    void aVerdictUnderABoundTheTestCannotLengthenIsNotRetried() {
        var attempts = new ArrayList<Integer>();
        var verdict = new AssertionError("a trusted login waited for the key fetch");
        var thrown = assertThrows(
                AssertionError.class,
                () -> Rerun.onFixtureMiss(
                        "trusted logins",
                        attempt -> {
                            attempts.add(attempt.number());
                            attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                            pass(Duration.ofSeconds(1));
                            throw verdict;
                        },
                        LIMIT,
                        this::now));
        assertSame(verdict, thrown);
        assertEquals(List.of(1), attempts);
    }

    @Test
    void aCheckedWindowStaysOpenForWhatFollowsAndALateFailureAfterItIsAMiss() throws Exception {
        var attempts = new ArrayList<Integer>();
        Rerun.onFixtureMiss(
                "the login waits for the held fetch",
                attempt -> {
                    attempts.add(attempt.number());
                    var held = attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                    pass(Duration.ofSeconds(1));
                    held.check();
                    // Released in time, but in the first attempt the answer came after the deadline.
                    pass(Duration.ofSeconds(attempt.number() == 1 ? 6 : 1));
                    if (!held.open()) throw new AssertionError("the login was refused as an outage");
                    held.end();
                },
                LIMIT,
                this::now);
        assertEquals(List.of(1, 2), attempts);
    }

    @Test
    void aLateCheckIsAMiss() throws Exception {
        var attempts = new ArrayList<Integer>();
        Rerun.onFixtureMiss(
                "the login waits for the held fetch",
                attempt -> {
                    attempts.add(attempt.number());
                    var held = attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                    pass(Duration.ofSeconds(attempt.number() == 1 ? 6 : 1));
                    held.check();
                    held.end();
                },
                LIMIT,
                this::now);
        assertEquals(List.of(1, 2), attempts);
    }

    @Test
    void anEndedWindowNoLongerBindsWhatFollows() throws Exception {
        var attempts = new ArrayList<Integer>();
        var verdict = new AssertionError("a second fetch was made");
        var thrown = assertThrows(
                AssertionError.class,
                () -> Rerun.onFixtureMiss(
                        "the login waits for the held fetch",
                        attempt -> {
                            attempts.add(attempt.number());
                            var held =
                                    attempt.within(Duration.ofSeconds(5), "the request deadline passed under the hold");
                            pass(Duration.ofSeconds(1));
                            held.check();
                            // Everything passed; reaching the end late is no miss.
                            pass(Duration.ofSeconds(30));
                            held.end();
                            throw verdict;
                        },
                        LIMIT,
                        this::now));
        assertSame(verdict, thrown);
        assertEquals(List.of(1), attempts);
    }
}
