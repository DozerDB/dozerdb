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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Reruns a scenario whose fixture depends on real time, so that a slow or loaded machine cannot turn into a verdict
 * on the product. Such a scenario has a step that must be done before something outside the test's control happens:
 * work admitted before a real token expires, or a look at a login while the product's own request deadline has not
 * yet ended the key fetch the test holds. The scenario opens a {@link Window} for that step and reports it
 * {@link Window#met met} (or {@link Window#check checked}, then {@link Window#end ended}). When the instant had
 * passed by then, or the scenario failed while the window was open and its instant had passed, the attempt proves
 * nothing either way: it is a <em>fixture miss</em>, and the scenario runs again.
 *
 * <ul>
 *   <li>{@link #withLifetime} doubles the token lifetime for each further attempt, up to the {@link WaitLimit}.
 *   <li>{@link #onFixtureMiss} runs the same scenario again until the {@link WaitLimit} has passed, for a bound the
 *       test cannot lengthen (a product deadline).
 * </ul>
 *
 * <p>A failure outside a missed window is the product's and is thrown at once, never retried. A scenario that
 * misses in every attempt fails: no assertion is skipped and none passes by default. The failure says that it may be
 * the product that takes the time, which is how a defect that makes a caller wait shows, and its cause is the last
 * attempt's miss with that attempt's own failure suppressed in it.
 *
 * <p>Every rerun prints one {@code [fixture]} line with the failure it hid. A defect that shows only now and then is
 * visible nowhere else, so whoever reports a run reports how many of these lines it has.
 */
public final class Rerun {
    private static final String EITHER =
            " Either the host stalled every time, or the product itself takes that long: a defect.";

    private Rerun() {}

    /** The fixture did not hold what the scenario needs: not a verdict on the product. */
    public static final class FixtureMiss extends AssertionError {
        FixtureMiss(String message) {
            super(message);
        }

        /** The miss of every attempt: caused by the last one, which holds that attempt's failure. */
        FixtureMiss(String message, FixtureMiss last) {
            super(message, last);
        }

        /** What the rerun hides: the failure the missed attempt ended with, on one line; empty without one. */
        private String hidden() {
            if (getSuppressed().length == 0) return "";
            return "; the attempt failed with "
                    + getSuppressed()[0].toString().replaceAll("\\s+", " ").strip();
        }
    }

    /** One run of the scenario. */
    @FunctionalInterface
    public interface Scenario {
        void run(Attempt attempt) throws Exception;
    }

    /** A step that must be done before an instant the test does not control. */
    public static final class Window {
        private final Attempt attempt;
        private final Instant end;
        private final String what;

        private Window(Attempt attempt, Instant end, String what) {
            this.attempt = attempt;
            this.end = end;
            this.what = what;
        }

        /** Whether the instant has not passed yet. */
        public boolean open() {
            return attempt.now.get().isBefore(end);
        }

        /**
         * The step is done. When its instant had already passed the attempt is a fixture miss; otherwise everything
         * the scenario observed so far happened inside the window, and what follows is no longer bound by it.
         */
        public void met() {
            check();
            end();
        }

        /**
         * As {@link #met}, but what follows stays bound by the window: a failure after its instant is still a
         * fixture miss, until {@link #end}. For a step whose outcome only shows after the test lets go (the answer
         * of a key endpoint released in time can still arrive after the product's deadline).
         */
        public void check() {
            if (!open()) {
                end();
                throw new FixtureMiss(what);
            }
        }

        /** What follows is no longer bound by the window. Reaching this late is no miss: nothing failed. */
        public void end() {
            attempt.open.remove(this);
        }
    }

    /** What one attempt runs with. */
    public static final class Attempt {
        private final int number;
        private final Duration lifetime;
        private final Supplier<Instant> now;
        private final List<Window> open = new ArrayList<>();

        private Attempt(int number, Duration lifetime, Supplier<Instant> now) {
            this.number = number;
            this.lifetime = lifetime;
            this.now = now;
        }

        /** The number of this attempt, from 1: a scenario names its working directory after it. */
        public int number() {
            return number;
        }

        /** The token lifetime of this attempt ({@link Rerun#withLifetime}). */
        public Duration lifetime() {
            if (lifetime == null) throw new IllegalStateException("this scenario has no lifetime");
            return lifetime;
        }

        /** Opens a window that ends at {@code instant}, such as a token's expiry. */
        public Window before(Instant instant, String what) {
            var window = new Window(this, instant, what);
            open.add(window);
            return window;
        }

        /** Opens a window that ends {@code bound} from now, such as a product deadline that starts with the step. */
        public Window within(Duration bound, String what) {
            return before(now.get().plus(bound), what);
        }

        private Window missed() {
            for (var window : open) if (!window.open()) return window;
            return null;
        }
    }

    /**
     * Runs the scenario with a token lifetime of {@code first}; after a fixture miss, again with twice the lifetime,
     * at most the {@link WaitLimit}. A miss at that lifetime fails the test.
     */
    public static void withLifetime(String scenario, Duration first, Scenario run) throws Exception {
        withLifetime(scenario, first, run, WaitLimit.DURATION, Instant::now);
    }

    /**
     * Runs the scenario; after a fixture miss, again, until the {@link WaitLimit} has passed since the first attempt
     * began. A scenario that still misses then fails the test.
     */
    public static void onFixtureMiss(String scenario, Scenario run) throws Exception {
        onFixtureMiss(scenario, run, WaitLimit.DURATION, Instant::now);
    }

    static void withLifetime(String scenario, Duration first, Scenario run, Duration limit, Supplier<Instant> now)
            throws Exception {
        var lifetime = first.compareTo(limit) > 0 ? limit : first;
        for (int number = 1; ; number++) {
            var miss = attempt(run, new Attempt(number, lifetime, now));
            if (miss == null) return;
            if (lifetime.compareTo(limit) >= 0)
                throw new FixtureMiss(
                        "Missed in every attempt: " + scenario + ": " + miss.getMessage() + " in each of " + number
                                + " attempts, the last with a lifetime of " + lifetime + " (the wait limit)."
                                + EITHER,
                        miss);
            var doubled = lifetime.multipliedBy(2);
            var next = doubled.compareTo(limit) > 0 ? limit : doubled;
            System.err.println("[fixture] " + scenario + ": " + miss.getMessage() + " with a lifetime of " + lifetime
                    + "; running again with " + next + miss.hidden());
            lifetime = next;
        }
    }

    static void onFixtureMiss(String scenario, Scenario run, Duration limit, Supplier<Instant> now) throws Exception {
        var end = now.get().plus(limit);
        for (int number = 1; ; number++) {
            var miss = attempt(run, new Attempt(number, null, now));
            if (miss == null) return;
            if (!now.get().isBefore(end))
                throw new FixtureMiss(
                        "Missed in every attempt: " + scenario + ": " + miss.getMessage() + " in each of " + number
                                + " attempts within " + limit + " (the wait limit)." + EITHER,
                        miss);
            System.err.println("[fixture] " + scenario + ": " + miss.getMessage() + "; running again" + miss.hidden());
        }
    }

    /** Runs one attempt; returns its fixture miss, or {@code null} when it passed. Any other failure is thrown. */
    private static FixtureMiss attempt(Scenario run, Attempt attempt) throws Exception {
        try {
            run.run(attempt);
        } catch (FixtureMiss miss) {
            return miss;
        } catch (Exception | AssertionError failure) {
            // A failure while a window is open and its instant has passed is what the missed fixture caused.
            var missed = attempt.missed();
            if (missed == null) throw failure;
            var miss = new FixtureMiss(missed.what);
            miss.addSuppressed(failure);
            return miss;
        }
        // A window the scenario never reported is judged where the scenario ended.
        var missed = attempt.missed();
        return missed == null ? null : new FixtureMiss(missed.what);
    }
}
