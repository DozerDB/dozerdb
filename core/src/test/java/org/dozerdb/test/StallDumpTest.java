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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StallDumpTest {
    @Test
    void aStepWithinTheLimitWritesNothingAndPasses(@TempDir Path directory) throws Exception {
        StallDump.watch("quick step", () -> {}, Duration.ofSeconds(60), Duration.ofSeconds(60), directory);

        try (var files = Files.list(directory)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void aStepPastTheLimitIsDumpedWhileItRunsAndFailsOnceItReturns(@TempDir Path directory) throws Exception {
        var release = new CountDownLatch(1);
        var parked = new Thread(
                () -> {
                    try {
                        release.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                },
                "stalled-worker-of-the-step");
        parked.start();
        Path second = directory.resolve("stall-" + ProcessHandle.current().pid() + "-");

        AssertionError failure;
        try {
            failure = assertThrows(
                    AssertionError.class,
                    () -> StallDump.watch(
                            "stalled step",
                            () -> {
                                // The step ends only after the watcher has written its second dump.
                                long deadline = WaitLimit.deadline();
                                while (dumps(directory) < 2 && !WaitLimit.reached(deadline)) {
                                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                                }
                            },
                            Duration.ofMillis(50),
                            Duration.ofMillis(50),
                            directory));
        } finally {
            // The worker stays parked until the watch has returned: a tick that began its dump just before the step
            // ended finishes it while the step's threads are still there, so every dump shows the worker.
            release.countDown();
        }
        parked.join(WaitLimit.MILLIS);

        assertTrue(failure.getMessage().startsWith("stalled step took "), failure.getMessage());
        assertTrue(failure.getMessage().contains(WaitLimit.PROPERTY), failure.getMessage());
        assertTrue(failure.getMessage().contains(second.toString()), failure.getMessage());
        assertTrue(dumps(directory) >= 2);
        try (var files = Files.list(directory)) {
            for (Path file : files.filter(StallDumpTest::isDump).toList()) {
                var dump = Files.readString(file);
                assertTrue(dump.startsWith("stalled step running for "), dump);
                assertTrue(dump.contains("\"stalled-worker-of-the-step\""), dump);
                assertTrue(dump.contains("StallDumpTest"), dump);
                assertTrue(dump.contains("load average"), dump);
            }
        }
        assertFalse(parked.isAlive());
    }

    @Test
    void aStepThatReturnsWhileADumpIsWrittenNamesThatDump(@TempDir Path directory) throws Exception {
        var writing = new CountDownLatch(1);
        var sawWriting = new AtomicBoolean();

        var failure = assertThrows(
                AssertionError.class,
                () -> StallDump.watch(
                        "step ending during a dump",
                        () -> sawWriting.set(await(writing)),
                        Duration.ofMillis(10),
                        Duration.ofSeconds(60),
                        directory,
                        () -> {
                            // The step returns now, while this dump is still half written.
                            writing.countDown();
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
                        }));

        assertTrue(sawWriting.get(), "the watcher began a dump");
        try (var files = Files.list(directory)) {
            var written = files.toList();
            assertEquals(1, written.size(), written.toString());
            assertTrue(isDump(written.get(0)), written.toString());
            assertTrue(failure.getMessage().contains(written.get(0).toString()), failure.getMessage());
        }
    }

    @Test
    void aStepWithinTheLimitLeavesNoDumpScheduled(@TempDir Path directory) {
        // An earlier watch's periodic dump that was cancelled just after a run, while the executor was putting it
        // back in its queue, stays there, cancelled, until its next time, and then ends without a dump. The count
        // below is this watch's own once no such leftover is queued.
        long deadline = WaitLimit.deadline();
        while (StallDump.scheduled() > 0 && !WaitLimit.reached(deadline)) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        assertEquals(0, StallDump.scheduled(), "an earlier watch's dump is still scheduled");

        StallDump.watch("quick step", () -> {}, Duration.ofHours(1), Duration.ofHours(1), directory);

        assertEquals(0, StallDump.scheduled());
    }

    @Test
    void aChildJvmWaitsAsLongAsItsParentAndDumpsWhereItsParentDoes(@TempDir Path directory) throws Exception {
        var output = directory.resolve("child.log");
        var child = new ProcessBuilder(WaitLimit.childJvm("-XshowSettings:properties", "-version"))
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(WaitLimit.SECONDS, TimeUnit.SECONDS));
            var settings = Files.readString(output);
            assertEquals(0, child.exitValue(), settings);
            assertTrue(settings.contains(WaitLimit.PROPERTY + " = " + WaitLimit.SECONDS), settings);
            assertTrue(settings.contains("java.io.tmpdir = " + System.getProperty("java.io.tmpdir")), settings);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
    }

    @Test
    void aFailingStepKeepsItsOwnFailure(@TempDir Path directory) {
        var failure = assertThrows(
                IllegalStateException.class,
                () -> StallDump.watch(
                        "failing step",
                        () -> {
                            throw new IllegalStateException("the step's own failure");
                        },
                        Duration.ofSeconds(60),
                        Duration.ofSeconds(60),
                        directory));

        assertEquals("the step's own failure", failure.getMessage());
    }

    @Test
    void theLimitIsReadFromItsPropertyAndRefusesAValueThatIsNoPositiveNumber() {
        assertEquals(120, WaitLimit.configured(null));
        assertEquals(120, WaitLimit.configured(" "));
        assertEquals(300, WaitLimit.configured("300"));
        assertThrows(IllegalArgumentException.class, () -> WaitLimit.configured("soon"));
        assertThrows(IllegalArgumentException.class, () -> WaitLimit.configured("0"));
        assertEquals(TimeUnit.SECONDS.toNanos(WaitLimit.SECONDS), WaitLimit.NANOS);
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(WaitLimit.SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean isDump(Path file) {
        return file.getFileName().toString().endsWith(".txt");
    }

    private static long dumps(Path directory) {
        try (var files = Files.list(directory)) {
            return files.filter(StallDumpTest::isDump).count();
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }
}
