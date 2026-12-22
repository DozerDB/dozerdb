/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;
import org.neo4j.kernel.internal.GraphDatabaseAPI;
import org.neo4j.logging.internal.DatabaseLogService;
import org.neo4j.logging.internal.LogService;
import org.neo4j.logging.log4j.LoggerTarget;

/**
 * A failed login and an authorization denial always reach the security log, as they do on Neo4j, which writes
 * them on the thread that refuses: when the authentication-event queue is full, when the security logger is set
 * above INFO, and when the server stops with events still queued. Real Bolt and HTTP clients raise the events,
 * and the lines are read from the log files the server's own security logger writes.
 */
class FailureLineDeliveryIntegrationTest {
    private static final String ADMIN = "line-admin-password-1";
    private static final String READER = "line-reader-password-1";
    private static final String WRONG = "line-wrong-password-1";

    @Test
    void aFullQueueWritesEveryFailedLoginAndDenialOnTheThreadThatRaisedIt(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var sink = new RecordingSink(true);
        try (var server = server(sink, log).build()) {
            sink.writeTo(server);
            try (var admin = administrator(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                // The first login's event is in the delivery thread's hands and stays there: nothing leaves the queue.
                assertTrue(sink.entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS));
                int boltLogins = 40, httpLogins = 10, boltDenials = 40, httpDenials = 10;
                for (int i = 0; i < boltLogins; i++) failedBoltLogin(server, "bolt-ghost-" + i);
                // Java 17's HttpClient is not closeable.
                var client = HttpClient.newHttpClient();
                {
                    for (int i = 0; i < httpLogins; i++)
                        assertEquals(
                                401,
                                http(client, server.httpURI(), "http-ghost-" + i, WRONG, "RETURN 1")
                                        .statusCode());
                    try (var reader = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("linereader", READER));
                            var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
                        for (int i = 0; i < boltDenials; i++)
                            assertThrows(Neo4jException.class, () -> graph.run("CREATE (:Refused)")
                                    .consume());
                        assertEquals(
                                0,
                                graph.run("MATCH (n:Refused) RETURN count(n) AS n")
                                        .single()
                                        .get("n")
                                        .asInt());
                    }
                    for (int i = 0; i < httpDenials; i++) {
                        var denied = http(client, server.httpURI(), "linereader", READER, "CREATE (:Refused)");
                        assertTrue(denied.body().contains("Security.Forbidden"), denied.body());
                    }
                }

                // The delivery thread has written nothing, so every line in the log was written by a client's thread.
                var full = health(system);
                assertEquals(1, full.get("inFlight").asLong(), full.toString());
                assertEquals(16, full.get("queued").asLong(), full.toString());
                assertEquals(
                        1,
                        log.matching(
                                        "action=AUTHENTICATION_FAILURE",
                                        "attemptedUser=bolt-ghost-" + (boltLogins - 1) + " ")
                                .size(),
                        "A failed login that found the queue full is in the log before the queue moves:\n"
                                + log.text());
                long byCaller = full.get("synchronous").asLong();
                assertEquals(sink.written(), byCaller, full.toString());
                assertEquals(byCaller, full.get("appended").asLong(), full.toString());
                assertEquals(byCaller, events(log, null).size());
                // Nothing is dropped for want of room, a successful login included: each HTTP request of the reader
                // logged in, and those logins found the queue full too.
                long observed = full.get("observed").asLong();
                assertEquals(0, full.get("dropped").asLong(), full.toString());
                assertEquals(observed - 17, byCaller, full.toString());
                assertTrue(
                        from(events(log, "AUTHENTICATION_SUCCESS"), "http") >= httpDenials,
                        "The reader's HTTP logins are in the log before the queue moves:\n" + log.text());
                assertEquals("HEALTHY", full.get("status").asString(), full.toString());

                sink.gate.countDown();
                sink.awaitWritten(observed);
                assertEquals(List.of(), sink.errors());
                var drained = health(system);
                assertEquals(observed, drained.get("observed").asLong(), drained.toString());
                assertEquals(0, drained.get("dropped").asLong(), drained.toString());
                assertEquals(observed, drained.get("appended").asLong(), drained.toString());
                assertEquals(byCaller, drained.get("synchronous").asLong(), drained.toString());
                assertEquals(0, drained.get("queued").asLong(), drained.toString());
                assertEquals(0, drained.get("deliveryFailures").asLong(), drained.toString());
                assertEquals("HEALTHY", drained.get("status").asString(), drained.toString());

                // No line twice, none lost: every sequence number from the first event to the last, once.
                var all = events(log, null);
                assertEquals(observed, all.size());
                assertEquals(
                        all.size(),
                        all.stream().map(e -> e.get("eventId")).distinct().count());
                assertEquals(
                        java.util.stream.LongStream.rangeClosed(1, observed)
                                .boxed()
                                .collect(java.util.stream.Collectors.toSet()),
                        all.stream()
                                .map(e -> ((Number) e.get("sequence")).longValue())
                                .collect(java.util.stream.Collectors.toSet()));
                var failures = events(log, "AUTHENTICATION_FAILURE");
                for (int i = 0; i < boltLogins; i++) assertEquals(1, attempts(failures, "bolt-ghost-" + i));
                for (int i = 0; i < httpLogins; i++) assertEquals(1, attempts(failures, "http-ghost-" + i));
                var denials = events(log, "AUTHORIZATION_DENIED").stream()
                        .filter(e -> "linereader".equals(e.get("executingUser")))
                        .toList();
                assertEquals(boltDenials, from(denials, "bolt"), denials.toString());
                assertEquals(httpDenials, from(denials, "http"), denials.toString());
            }
        }
    }

    @Test
    void aSecurityLogAtWarnStillGetsFailedLoginsAndDenials(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"), "WARN");
        var sink = new RecordingSink(false);
        try (var server = server(sink, log).build()) {
            sink.writeTo(server);
            try (var admin = administrator(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                failedBoltLogin(server, "warn-bolt-ghost");
                try (var reader = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("linereader", READER));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
                    assertThrows(Neo4jException.class, () -> graph.run("CREATE (:Refused)")
                            .consume());
                }
                // Java 17's HttpClient is not closeable.
                var client = HttpClient.newHttpClient();
                {
                    assertEquals(
                            401,
                            http(client, server.httpURI(), "warn-http-ghost", WRONG, "RETURN 1")
                                    .statusCode());
                    var denied = http(client, server.httpURI(), "linereader", READER, "CREATE (:Refused)");
                    assertTrue(denied.body().contains("Security.Forbidden"), denied.body());
                }
                var busy = health(system);
                sink.awaitWritten(
                        busy.get("observed").asLong() - busy.get("dropped").asLong());
                assertEquals(List.of(), sink.errors(), "Nothing fails to be written because the level is WARN");

                assertEquals(
                        1,
                        log.matching("ERROR", "action=AUTHENTICATION_FAILURE", "attemptedUser=warn-bolt-ghost ")
                                .size(),
                        log.text());
                assertEquals(
                        1,
                        log.matching("ERROR", "action=AUTHENTICATION_FAILURE", "attemptedUser=warn-http-ghost ")
                                .size(),
                        log.text());
                var denials = events(log, "AUTHORIZATION_DENIED").stream()
                        .filter(e -> "linereader".equals(e.get("executingUser")))
                        .toList();
                assertEquals(1, from(denials, "bolt"), denials.toString());
                assertEquals(1, from(denials, "http"), denials.toString());
                assertEquals(
                        2,
                        log.matching("ERROR", "[linereader:linereader]", "action=AUTHORIZATION_DENIED")
                                .size(),
                        log.text());
                // The level leaves out what an operator chose to leave out, and only that.
                assertTrue(log.matching("action=AUTHENTICATION_SUCCESS").isEmpty(), log.text());
                assertTrue(log.lines().stream().allMatch(line -> line.startsWith("ERROR") || line.startsWith("WARN")));

                var settled = health(system);
                assertEquals(0, settled.get("dropped").asLong(), settled.toString());
                assertEquals(0, settled.get("deliveryFailures").asLong(), settled.toString());
                assertEquals(0, settled.get("queued").asLong(), settled.toString());
                assertTrue(settled.get("suppressed").asLong() >= 3, "The successful logins: " + settled);
                assertEquals("HEALTHY", settled.get("status").asString(), settled.toString());
            }
        }
    }

    /**
     * The line of a transaction DozerDB terminates because its authorization ended does not pass through the
     * queue: it is written by the thread that publishes the change, at WARN, while the queue is full and nothing
     * leaves it, and with the security logger above INFO.
     */
    @Test
    void aTransactionTerminatedWhileTheQueueIsFullHasItsLineAtWarn(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"), "WARN");
        var sink = new RecordingSink(true);
        try (var server = server(sink, log).build()) {
            sink.writeTo(server);
            try (var admin = administrator(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                // At WARN a successful login is not an event, so the first failed login is the one that stalls.
                // The delivery thread must hold the first event before the queue fills, or a login thread would
                // be the one that stalls in the sink.
                int logins = 20;
                failedBoltLogin(server, "full-ghost-0");
                assertTrue(sink.entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS));
                for (int i = 1; i < logins; i++) failedBoltLogin(server, "full-ghost-" + i);
                try (var reader = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("linereader", READER));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"));
                        var open = graph.beginTransaction()) {
                    assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                    var full = health(system);
                    assertEquals(1, full.get("inFlight").asLong(), full.toString());
                    assertEquals(16, full.get("queued").asLong(), full.toString());

                    system.run("REVOKE ROLE reader FROM linereader").consume();
                    var refused = assertThrows(
                            Neo4jException.class, () -> open.run("RETURN 2").consume());
                    assertEquals("Neo.ClientError.Security.AuthorizationExpired", refused.code(), refused.toString());
                }
                String[] termination = {
                    "[linereader:linereader]",
                    "action=TRANSACTION_TERMINATED resource=database:neo4j outcome=REFUSED reason=AUTHORIZATION_ENDED"
                };
                assertTrue(log.await(termination).startsWith("WARN "), log.text());
                // The queue has not moved: the line was not waiting behind the events it holds.
                var still = health(system);
                assertEquals(1, still.get("inFlight").asLong(), still.toString());
                assertEquals(16, still.get("queued").asLong(), still.toString());
                assertEquals(0, still.get("dropped").asLong(), still.toString());
                assertEquals(1, log.matching(termination).size(), log.text());

                sink.gate.countDown();
                sink.awaitWritten(
                        still.get("observed").asLong() - still.get("dropped").asLong());
                assertEquals(List.of(), sink.errors());
                var failures = events(log, "AUTHENTICATION_FAILURE");
                for (int i = 0; i < logins; i++) assertEquals(1, attempts(failures, "full-ghost-" + i), log.text());
                assertEquals(1, log.matching(termination).size(), log.text());
                assertTrue(log.lines().stream().allMatch(line -> line.startsWith("ERROR") || line.startsWith("WARN")));
            }
        }
    }

    /**
     * A line the log rejects is the one way a full queue loses an event. It is counted, and the next line the log
     * takes names the loss: {@code droppedBeforeAppend} and the sequence bounds of the gap. No flood and no timing
     * decides it: the delivery thread is held, the queue is filled by real failed logins, and the log rejects the
     * line of one chosen login.
     */
    @Test
    void aLineTheLogRejectsIsCountedAndTheNextLineInTheSecurityLogNamesTheGap(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var sink = new RecordingSink(true);
        sink.reject = "rejected-ghost";
        try (var server = server(sink, log).build()) {
            sink.writeTo(server);
            try (var admin = administrator(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                assertTrue(sink.entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS));
                // More failed logins than the queue holds: the queue is full whatever else is in it.
                for (int i = 0; i < 20; i++) failedBoltLogin(server, "fill-ghost-" + i);
                var full = health(system);
                assertEquals(16, full.get("queued").asLong(), full.toString());
                assertEquals(0, full.get("dropped").asLong(), full.toString());
                assertEquals("HEALTHY", full.get("status").asString(), full.toString());

                // The log rejects this login's line, written by the thread that refused the login.
                failedBoltLogin(server, "rejected-ghost");
                long gap = sink.rejectedSequence;
                assertTrue(gap > 0, "the log was handed the rejected line");
                var dropped = health(system);
                assertEquals(1, dropped.get("dropped").asLong(), dropped.toString());
                assertEquals(1, dropped.get("deliveryFailures").asLong(), dropped.toString());
                assertEquals(gap, dropped.get("firstGapSequence").asLong(), dropped.toString());
                assertEquals(gap, dropped.get("lastGapSequence").asLong(), dropped.toString());
                assertEquals("LOG_REJECTED_LINE", dropped.get("reason").asString(), dropped.toString());
                assertEquals("DEGRADED", dropped.get("status").asString(), dropped.toString());
                assertEquals(
                        dropped.get("observed").asLong(),
                        dropped.get("appended").asLong()
                                + dropped.get("dropped").asLong()
                                + dropped.get("queued").asLong()
                                + dropped.get("inFlight").asLong(),
                        dropped.toString());
                assertTrue(log.matching("attemptedUser=rejected-ghost ").isEmpty(), log.text());
                assertFalse(log.text().contains("canary"), log.text());

                // The next failed login also finds the queue full; its line is the first written after the loss.
                failedBoltLogin(server, "after-ghost");
                var after = log.matching("action=AUTHENTICATION_FAILURE", "attemptedUser=after-ghost ");
                assertEquals(1, after.size(), log.text());
                assertTrue(after.get(0).startsWith("ERROR"), after.get(0));
                assertTrue(
                        after.get(0)
                                .contains(" droppedBeforeAppend=1 firstGapSequence=" + gap + " lastGapSequence=" + gap
                                        + " "),
                        after.get(0));
                var afterEvent = events(log, "AUTHENTICATION_FAILURE").stream()
                        .filter(e -> "after-ghost".equals(e.get("attemptedUser")))
                        .findFirst()
                        .orElseThrow();
                assertEquals(1L, ((Number) afterEvent.get("droppedBeforeAppend")).longValue(), afterEvent.toString());
                assertEquals(gap, ((Number) afterEvent.get("firstGapSequence")).longValue(), afterEvent.toString());
                assertEquals(gap, ((Number) afterEvent.get("lastGapSequence")).longValue(), afterEvent.toString());
                // Lines written before the loss do not name it.
                for (var event : events(log, null))
                    if (!"after-ghost".equals(event.get("attemptedUser")))
                        assertEquals(0L, ((Number) event.get("droppedBeforeAppend")).longValue(), event.toString());

                // Delivery resumes. The queued events are written once each, and each names the gap it follows.
                long observed = health(system).get("observed").asLong();
                sink.gate.countDown();
                sink.awaitWritten(observed - 1);
                assertEquals(List.of(), sink.errors());
                var drained = health(system);
                assertEquals(observed, drained.get("observed").asLong(), drained.toString());
                assertEquals(observed - 1, drained.get("appended").asLong(), drained.toString());
                assertEquals(1, drained.get("dropped").asLong(), drained.toString());
                assertEquals(0, drained.get("queued").asLong(), drained.toString());
                assertEquals(
                        "DEGRADED", drained.get("status").asString(), "A loss stays visible: " + drained.toString());
                var all = events(log, null);
                var sequences = all.stream()
                        .map(e -> ((Number) e.get("sequence")).longValue())
                        .collect(java.util.stream.Collectors.toSet());
                assertEquals(all.size(), sequences.size(), "No line is written twice");
                var expected = java.util.stream.LongStream.rangeClosed(1, observed)
                        .filter(sequence -> sequence != gap)
                        .boxed()
                        .collect(java.util.stream.Collectors.toSet());
                assertEquals(expected, sequences, "Every event but the rejected one is in the log");
                // The after-ghost line and the 16 queued ones were handed to the log after the loss; all name it.
                var named = sink.namedAfterLoss();
                assertTrue(named.size() >= 17, named.toString());
                assertTrue(named.stream().allMatch(count -> count == 1L), named.toString());
            }
        }
    }

    @Test
    void stoppingTheServerWritesTheFailedLoginsStillQueued(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var sink = new RecordingSink(true);
        int logins = 3;
        try (var server = server(sink, log).build()) {
            sink.writeTo(server);
            try (var admin = administrator(server)) {
                assertTrue(sink.entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS));
                for (int i = 0; i < logins; i++) failedBoltLogin(server, "queued-ghost-" + i);
            }
            assertTrue(events(log, null).isEmpty(), "The queue holds every event while the first is stalled");
        }
        // The server stopped with the delivery thread stalled; it never opened the gate.
        var failures = events(log, "AUTHENTICATION_FAILURE");
        for (int i = 0; i < logins; i++) assertEquals(1, attempts(failures, "queued-ghost-" + i), log.text());
        var all = events(log, null);
        assertEquals(
                all.size(), all.stream().map(e -> e.get("eventId")).distinct().count());
        assertFalse(events(log, "AUTHENTICATION_SUCCESS").isEmpty(), "Queued successful logins are written too");
    }

    @Test
    void aStopTheLogHoldsUpCountsTheEventsItLeavesBehindAsDropped(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var sink = new RecordingSink(true, true);
        try {
            ProviderEvents events;
            ProviderEvents.Health before;
            try (var server = server(sink, log).build()) {
                sink.writeTo(server);
                events = ((GraphDatabaseAPI) server.defaultDatabaseService())
                        .getDependencyResolver()
                        .resolveDependency(ProviderEvents.class);
                try (var admin = administrator(server)) {
                    assertTrue(sink.entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS));
                    for (int i = 0; i < 3; i++) failedBoltLogin(server, "left-ghost-" + i);
                }
                before = events.health();
                assertTrue(before.queued >= 3, "The failed logins wait in the queue: " + before.queued);
                assertEquals(0, before.dropped);
            }
            // The delivery thread never came back from the log, so the stop gave up waiting for it.
            var after = events.health();
            assertEquals(before.queued, after.dropped, "Every event left in the queue is counted");
            assertEquals(0, after.queued);
            assertEquals(1, after.inFlight);
            assertEquals(after.observed, after.appended + after.dropped + after.queued + after.inFlight);
            assertEquals("STOPPED", after.reason);
            assertEquals("DEGRADED", after.status);
            assertTrue(events(log, "AUTHENTICATION_FAILURE").isEmpty(), "Nothing was written behind the held event");
        } finally {
            sink.gate.countDown();
        }
    }

    /**
     * Writes to the server's own security logger and counts what it wrote, so a test waits for lines without
     * polling the file. When {@code stalling}, its first call (the delivery thread's, with the first login) waits
     * for {@link #gate}: delivery stops while every other caller still reaches the log. When also {@code holding},
     * that wait ignores interrupts, as an appender stuck in a write does. When {@link #reject} names a user, the
     * line of that user's event is rejected as a failing appender rejects it.
     */
    private static final class RecordingSink implements ProviderEvents.Sink {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        /** The attempted user whose line this sink rejects, or {@code null}. */
        volatile String reject;
        /** The sequence of the line rejected for {@link #reject}, once rejected. */
        volatile long rejectedSequence;
        /** {@code droppedBeforeAppend} of every line handed to the log after the rejection, in that order. */
        private final List<Long> namedAfterLoss = new ArrayList<>();

        private final CountDownLatch ready = new CountDownLatch(1);
        private final AtomicBoolean stall;
        private final boolean holding;
        private final List<Throwable> errors = new ArrayList<>();
        private volatile ProviderEvents.Sink log;
        private long written;

        RecordingSink(boolean stalling) {
            this(stalling, false);
        }

        RecordingSink(boolean stalling, boolean holding) {
            stall = new AtomicBoolean(stalling);
            this.holding = holding;
        }

        void writeTo(Neo4j server) {
            // The server's own log service, the one the product writes through. Neo4j 5.26 gives each database a log
            // service of its own, which puts the database name before every message and so writes a structured
            // entry as plain text, and whose logs do not tell their level.
            LogService own = null;
            for (var service : ((GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveTypeDependencies(LogService.class))
                if (!(service instanceof DatabaseLogService)) own = service;
            assertTrue(own != null, "The server's log service is a dependency");
            log = ProviderEvents.securityLog(
                    own.getInternalLogProvider().getLog(LoggerTarget.SECURITY_LOGGER.getTarget()));
            ready.countDown();
        }

        @Override
        public boolean writes(ProviderEvents.Action action) {
            var target = log;
            return target == null || target.writes(action);
        }

        @Override
        public void append(Map<String, Object> event) throws Exception {
            ready.await();
            boolean afterLoss = rejectedSequence > 0;
            if (reject != null && reject.equals(event.get("attemptedUser"))) {
                rejectedSequence = (Long) event.get("sequence");
                throw new java.io.IOException("rejected-line-canary");
            }
            if (stall.compareAndSet(true, false)) {
                entered.countDown();
                if (holding) {
                    boolean interrupted = false;
                    while (true) {
                        try {
                            gate.await();
                            break;
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                    if (interrupted) Thread.currentThread().interrupt();
                } else gate.await();
            }
            try {
                log.append(event);
            } catch (Exception | Error failure) {
                synchronized (this) {
                    errors.add(failure);
                    notifyAll();
                }
                throw failure;
            }
            synchronized (this) {
                written++;
                if (afterLoss) namedAfterLoss.add(((Number) event.get("droppedBeforeAppend")).longValue());
                notifyAll();
            }
        }

        synchronized long written() {
            return written;
        }

        synchronized List<Long> namedAfterLoss() {
            return List.copyOf(namedAfterLoss);
        }

        synchronized List<Throwable> errors() {
            return List.copyOf(errors);
        }

        /** Returns when {@code expected} events are written or one could not be written. */
        void awaitWritten(long expected) {
            WaitLimit.until(
                    expected + " events are written or one could not be",
                    () -> written() >= expected || !errors().isEmpty(),
                    () -> "written " + written() + " of " + expected + " events");
        }
    }

    private static Neo4jBuilder server(ProviderEvents.Sink sink, SecurityLogFile log) {
        return new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
            @Override
            protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                    org.neo4j.configuration.Config config, org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                var extra = new org.neo4j.collection.Dependencies();
                extra.satisfyDependency(sink);
                return super.createNeo(
                        config,
                        org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                .dependencies(extra));
            }
        }.withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.authentication_event_queue_capacity, 16)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration());
    }

    /**
     * Sets the administrator's password, creates the user {@code linereader} with the role {@code reader}, and
     * returns the administrator's driver. It has one connection, so no call through it logs in again.
     */
    private static Driver administrator(Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
            session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN + "'")
                    .consume();
        }
        var admin = GraphDatabase.driver(
                server.boltURI(),
                AuthTokens.basic("neo4j", ADMIN),
                Config.builder().withMaxConnectionPoolSize(1).build());
        try (var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER linereader SET PASSWORD '" + READER + "' CHANGE NOT REQUIRED")
                    .consume();
            system.run("GRANT ROLE reader TO linereader").consume();
        } catch (RuntimeException | Error failure) {
            admin.close();
            throw failure;
        }
        return admin;
    }

    private static void failedBoltLogin(Neo4j server, String user) {
        try (var refused = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(user, WRONG))) {
            assertThrows(Neo4jException.class, refused::verifyConnectivity);
        }
    }

    private static Record health(Session system) {
        return system.run("CALL dozerdb.security.authenticationHealth()").single();
    }

    /** The authentication and denial events in the log, all of them or those of one action, as written. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(SecurityLogFile log, String action) throws Exception {
        var events = new ArrayList<Map<String, Object>>();
        for (var entry : log.entries())
            if (entry.get("dozerdb") instanceof Map<?, ?> extension
                    && extension.containsKey("sequence")
                    && (action == null || action.equals(extension.get("action")))) {
                var event = new java.util.LinkedHashMap<String, Object>((Map<String, Object>) extension);
                event.put("executingUser", entry.get("executingUser"));
                event.put("source", entry.get("source"));
                events.add(event);
            }
        return events;
    }

    private static long attempts(List<Map<String, Object>> failures, String user) {
        return failures.stream()
                .filter(e -> user.equals(e.get("attemptedUser")))
                .count();
    }

    private static long from(List<Map<String, Object>> events, String protocol) {
        return events.stream()
                .filter(e -> String.valueOf(e.get("source")).startsWith(protocol))
                .count();
    }

    private static HttpResponse<String> http(
            HttpClient client, URI base, String user, String password, String statement) throws Exception {
        String body = new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(Map.of("statements", List.of(Map.of("statement", statement))));
        return client.send(
                HttpRequest.newBuilder(base.resolve("db/neo4j/tx/commit"))
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (user + ":" + password).getBytes(StandardCharsets.UTF_8)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
