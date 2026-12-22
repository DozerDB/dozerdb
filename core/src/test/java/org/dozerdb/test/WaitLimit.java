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

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The limit of every polling wait in the tests of every module: how long a test waits for something that must
 * happen (a log line, a latch, a task's result, a child process) before it reports that it did not. Such a wait
 * returns as soon as its condition holds, so the limit costs a passing run nothing and only has to be long enough
 * for a loaded or slow machine. It is not for a timing assertion (something that must happen within a given time);
 * those keep their own value.
 *
 * <p>A test that polls for a condition calls {@link #until}; one that waits on a latch, a task or a process passes
 * {@link #SECONDS} or {@link #MILLIS} to that wait. No test writes a number of its own for such a wait
 * ({@code scripts/check-wait-limits.py} refuses one).
 *
 * <p>The default is 120 seconds. A slower host raises it with the system property {@value #PROPERTY}, which the
 * build passes to the test JVMs ({@code -Ddozerdb.test.waitLimitSeconds=300} on the Maven command line). A child JVM a
 * test starts gets it through {@link #childJvm}.
 */
public final class WaitLimit {
    public static final String PROPERTY = "dozerdb.test.waitLimitSeconds";

    private static final long DEFAULT_SECONDS = 120;

    public static final long SECONDS = configured(System.getProperty(PROPERTY));
    public static final Duration DURATION = Duration.ofSeconds(SECONDS);
    public static final long MILLIS = DURATION.toMillis();
    public static final long NANOS = DURATION.toNanos();

    /**
     * The pause after the first look at a condition; it doubles after each further look up to the longest. A look can
     * cost a transaction, a whole log file or every thread's stack, so a long wait does not look every 10 ms.
     */
    private static final long FIRST_PAUSE_MILLIS = 10;

    private static final long LONGEST_PAUSE_MILLIS = 50;

    private WaitLimit() {}

    /** What a test waits for: looked at again and again until it holds. It may fail the test by throwing. */
    @FunctionalInterface
    public interface Condition<E extends Exception> {
        boolean holds() throws E;
    }

    /**
     * Waits until the condition holds, looking every 10 to 50 ms, and returns as soon as it does. The last look is at
     * the limit; there it fails with the description and the name of a dump of every thread
     * ({@link StallDump#now}). A wait that used more than a quarter of the limit prints a {@code [wait]} line, so
     * that a build log shows how much room is left.
     *
     * @param description what is awaited, as a clause after "until": "the security log names the login"
     */
    public static <E extends Exception> void until(String description, Condition<E> condition) throws E {
        until(description, condition, null);
    }

    /**
     * As {@link #until(String, Condition)}; the failure at the limit ends with what {@code found} returns then: what
     * the test saw instead of the awaited state (the log's text, the last row). It is not asked for before.
     */
    public static <E extends Exception> void until(String description, Condition<E> condition, Supplier<String> found)
            throws E {
        until(
                description,
                condition,
                found,
                DURATION,
                System::nanoTime,
                WaitLimit::pause,
                () -> StallDump.now("waiting until " + description));
    }

    static <E extends Exception> void until(
            String description,
            Condition<E> condition,
            Duration limit,
            LongSupplier nanos,
            LongConsumer pauseMillis,
            Supplier<String> dump)
            throws E {
        until(description, condition, null, limit, nanos, pauseMillis, dump);
    }

    static <E extends Exception> void until(
            String description,
            Condition<E> condition,
            Supplier<String> found,
            Duration limit,
            LongSupplier nanos,
            LongConsumer pauseMillis,
            Supplier<String> dump)
            throws E {
        long started = nanos.getAsLong();
        long pause = FIRST_PAUSE_MILLIS;
        while (!condition.holds()) {
            long left = limit.toNanos() - (nanos.getAsLong() - started);
            if (left <= 0) {
                throw new AssertionError("Timed out after " + limit + " waiting until " + description
                        + "; thread dump: " + dump.get() + (found == null ? "" : "; " + found.get()));
            }
            // Never past the limit: a pause that would end after it is cut, rounded up to a millisecond.
            pauseMillis.accept(Math.min(pause, (left + 999_999) / 1_000_000));
            pause = Math.min(2 * pause, LONGEST_PAUSE_MILLIS);
        }
        var waited = Duration.ofNanos(nanos.getAsLong() - started);
        if (waited.multipliedBy(4).compareTo(limit) > 0) {
            System.err.println("[wait] " + description + " held after " + waited.toSeconds() + " s of " + limit);
        }
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting", interrupted);
        }
    }

    /** The {@link System#nanoTime()} value at which a wait that starts now has reached the limit. */
    public static long deadline() {
        return System.nanoTime() + NANOS;
    }

    /** Whether a wait with the given {@link #deadline()} has reached the limit. */
    public static boolean reached(long deadline) {
        return System.nanoTime() - deadline >= 0;
    }

    /**
     * The command of a child JVM a test starts: this JVM's {@code java}, then this JVM's wait limit, temporary
     * directory and {@link StallDump} directory (when set), then the arguments. The child so waits as long as its
     * parent and writes its stall dumps where the parent's go (the module's {@code target} in a Maven run).
     */
    public static List<String> childJvm(String... arguments) {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-D" + PROPERTY + "=" + SECONDS);
        command.add("-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
        var dumps = System.getProperty(StallDump.DIRECTORY_PROPERTY);
        if (dumps != null) {
            command.add("-D" + StallDump.DIRECTORY_PROPERTY + "=" + dumps);
        }
        command.addAll(List.of(arguments));
        return command;
    }

    static long configured(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_SECONDS;
        }
        long seconds;
        try {
            seconds = Long.parseLong(value.trim());
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException(PROPERTY + " must be a number of seconds, not '" + value + "'");
        }
        if (seconds <= 0) {
            throw new IllegalArgumentException(PROPERTY + " must be positive, not " + seconds);
        }
        return seconds;
    }
}
