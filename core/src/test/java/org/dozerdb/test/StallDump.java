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

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells a slow step from a hung one. {@link #watch} runs a step that must finish within the {@link WaitLimit}; when
 * the step is still running at the limit it writes a dump of every thread, and two more at intervals, each with the
 * CPU time every thread has used. A thread that is hung shows the same stack and the same CPU time in every dump; one
 * that is slow shows progress. The step is never interrupted or abandoned: once it returns, an overrun fails with the
 * names of the dump files, so that a stall is not mistaken for a pass.
 *
 * <p>The dumps go to the directory named by the system property {@value #DIRECTORY_PROPERTY}, by default
 * {@code stall-dumps} in the test JVM's temporary directory (the module's {@code target} directory in a Maven run).
 */
public final class StallDump {
    public static final String DIRECTORY_PROPERTY = "dozerdb.test.stallDumpDirectory";

    private static final int DUMPS = 3;
    private static final Duration INTERVAL = Duration.ofSeconds(15);
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final ScheduledThreadPoolExecutor WATCHER = watcher();
    private static final Runnable NOTHING = () -> {};

    private StallDump() {}

    /** Runs the step, dumping every thread while it runs past the {@link WaitLimit} and failing once it has. */
    public static void watch(String step, Runnable action) {
        watch(step, action, WaitLimit.DURATION, INTERVAL, directory());
    }

    /**
     * Writes one dump of every thread now, for a wait that has just reached its limit, and returns the file to name
     * in the failure (or the reason none was written).
     */
    public static String now(String step) {
        var written = new ArrayList<Path>();
        dump(step, System.nanoTime() - WaitLimit.NANOS, directory(), SEQUENCE.incrementAndGet(), written, NOTHING);
        return written.isEmpty() ? "not written" : written.get(0).toString();
    }

    static void watch(String step, Runnable action, Duration limit, Duration interval, Path directory) {
        watch(step, action, limit, interval, directory, NOTHING);
    }

    /** As {@link #watch(String, Runnable)}; {@code whileWriting} runs while each dump is still half written. */
    static void watch(
            String step, Runnable action, Duration limit, Duration interval, Path directory, Runnable whileWriting) {
        var written = new CopyOnWriteArrayList<Path>();
        var ended = new boolean[1];
        long started = System.nanoTime();
        long sequence = SEQUENCE.incrementAndGet();
        var dumps = WATCHER.scheduleAtFixedRate(
                () -> {
                    synchronized (written) {
                        if (!ended[0] && written.size() < DUMPS) {
                            dump(step, started, directory, sequence, written, whileWriting);
                        }
                    }
                },
                limit.toNanos(),
                interval.toNanos(),
                TimeUnit.NANOSECONDS);
        try {
            action.run();
        } finally {
            dumps.cancel(false);
            // A dump under way when the step returned is finished first, so the failure names every file written;
            // none starts afterwards.
            synchronized (written) {
                ended[0] = true;
            }
        }
        var took = Duration.ofNanos(System.nanoTime() - started);
        if (took.compareTo(limit) > 0) {
            throw new AssertionError(step + " took " + took.toSeconds() + " s, over the wait limit of "
                    + limit.toSeconds() + " s (" + WaitLimit.PROPERTY + "); thread dumps: " + written);
        }
    }

    /** The number of dumps still scheduled by watches; none once every watch has returned. */
    static int scheduled() {
        return WATCHER.getQueue().size();
    }

    private static ScheduledThreadPoolExecutor watcher() {
        var watcher = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "dozerdb-stall-watch");
            thread.setDaemon(true);
            return thread;
        });
        // A step that returns before its limit leaves no cancelled dump behind in the queue.
        watcher.setRemoveOnCancelPolicy(true);
        return watcher;
    }

    private static Path directory() {
        var configured = System.getProperty(DIRECTORY_PROPERTY);
        return configured != null ? Path.of(configured) : Path.of(System.getProperty("java.io.tmpdir"), "stall-dumps");
    }

    private static void dump(
            String step, long started, Path directory, long sequence, List<Path> written, Runnable whileWriting) {
        try {
            Files.createDirectories(directory);
            var file = directory.resolve(
                    "stall-" + ProcessHandle.current().pid() + "-" + sequence + "-" + (written.size() + 1) + ".txt");
            // Written under another name and then moved, so that a reader never finds half a dump.
            var partial = directory.resolve(file.getFileName() + ".part");
            Files.write(partial, threads(step, started));
            whileWriting.run();
            Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE);
            written.add(file);
            System.err.println("[stall] " + step + " still running after "
                    + Duration.ofNanos(System.nanoTime() - started).toSeconds() + " s; thread dump " + file);
        } catch (IOException | RuntimeException failure) {
            System.err.println("[stall] " + step + ": no thread dump written: " + failure);
        }
    }

    private static List<String> threads(String step, long started) {
        var beans = ManagementFactory.getThreadMXBean();
        var lines = new ArrayList<String>();
        lines.add(step + " running for "
                + Duration.ofNanos(System.nanoTime() - started).toMillis() + " ms at "
                + Instant.now() + ", load average "
                + ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
        boolean cpu = beans.isThreadCpuTimeSupported() && beans.isThreadCpuTimeEnabled();
        for (ThreadInfo thread : beans.dumpAllThreads(true, true)) {
            lines.add("");
            lines.add("\"" + thread.getThreadName() + "\" id=" + thread.getThreadId() + " " + thread.getThreadState()
                    + (cpu
                            ? " cpu=" + TimeUnit.NANOSECONDS.toMillis(beans.getThreadCpuTime(thread.getThreadId()))
                                    + "ms"
                            : "")
                    + (thread.isInNative() ? " in native" : "")
                    + (thread.getLockName() != null ? " waiting on " + thread.getLockName() : "")
                    + (thread.getLockOwnerName() != null ? " held by \"" + thread.getLockOwnerName() + "\"" : ""));
            for (StackTraceElement frame : thread.getStackTrace()) {
                lines.add("\tat " + frame);
            }
        }
        return lines;
    }
}
