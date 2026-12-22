/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.dozerdb.security.AuthorizationLease;
import org.dozerdb.security.AuthorizationLifecycle;
import org.dozerdb.security.SecurityLogFile;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.graphdb.event.TransactionEventListenerAdapter;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Gate;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Hold;

/**
 * A transaction whose authorization ended has one security log line, read from the log file after real Bolt
 * clients acted: the line of its termination when the server ended it, which stands for every request the client
 * sends afterwards, or the line of the first request that the authorization itself refuses. A transaction that
 * only ran out of its admitted time is told apart from one whose authorization ended.
 */
class AuthorizationEndedLogIntegrationTest {
    private static final String PASSWORD = "release-password-123";

    @AfterEach
    void disarm() {
        Hold.gate.set(null);
    }

    private static Fixture fixture(SecurityLogFile log) {
        return new Fixture(
                AuthorizationLifecycle.NONE,
                Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()));
    }

    // Not a wait limit: the admitted transaction timeout under test, which waitOut waits past.
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    /**
     * A server whose transaction monitor runs once an hour: it does not terminate a transaction whose admitted
     * time is over, so the transaction's next request reaches the authorization itself.
     */
    private static Fixture unmonitored(SecurityLogFile log) {
        return new Fixture(
                AuthorizationLifecycle.NONE,
                Map.of(
                        GraphDatabaseSettings.server_logging_config_path,
                        log.configuration(),
                        GraphDatabaseSettings.transaction_monitor_check_interval,
                        Duration.ofHours(1)));
    }

    /** Waits until a transaction begun at {@code started} with {@link #TIMEOUT} is past its admitted time. */
    private static void waitOut(long started) {
        long until = started + TIMEOUT.toNanos() + TimeUnit.MILLISECONDS.toNanos(750);
        for (long left; (left = until - System.nanoTime()) > 0; ) LockSupport.parkNanos(left);
    }

    private static Driver driver(Fixture fixture, String user) {
        return GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic(user, PASSWORD));
    }

    /** The refusals written for {@code user} because its authorization ended. */
    private static List<Map<String, Object>> ended(SecurityLogFile log, String user) throws Exception {
        return reasoned(log, user, "AUTHORIZATION_ENDED");
    }

    private static List<Map<String, Object>> reasoned(SecurityLogFile log, String user, String reason)
            throws Exception {
        return log.actionEvents().stream()
                .filter(event -> reason.equals(event.get("reason")) && user.equals(event.get("executingUser")))
                .toList();
    }

    /** Every entry of the form this class is about that names {@code user}, whatever its action or reason. */
    private static List<Map<String, Object>> refusals(SecurityLogFile log, String user) throws Exception {
        return log.actionEvents().stream()
                .filter(event -> user.equals(event.get("executingUser")) && "REFUSED".equals(event.get("outcome")))
                .toList();
    }

    private static final String EXPIRED = "Neo.ClientError.Security.AuthorizationExpired";

    private static void assertTermination(Map<String, Object> entry, String user) {
        assertEquals("TRANSACTION_TERMINATED", entry.get("action"), entry.toString());
        assertEquals("AUTHORIZATION_ENDED", entry.get("reason"), entry.toString());
        assertEquals("database:neo4j", entry.get("resource"), entry.toString());
        assertActor(entry, user);
    }

    /**
     * Every entry is written before its client is answered. An administrator procedure's own entry, written
     * afterwards, shows that nothing of the refused request is still on its way to the log.
     */
    private static void settle(Fixture fixture, SecurityLogFile log) throws Exception {
        long before =
                log.matching("action=db.clearQueryCaches", "outcome=COMPLETED").size();
        try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("CALL db.clearQueryCaches()").consume();
        }
        log.awaitActions(
                "a later administrator procedure",
                events -> events.stream()
                                .filter(event -> "db.clearQueryCaches".equals(event.get("action"))
                                        && "COMPLETED".equals(event.get("outcome")))
                                .count()
                        > before);
    }

    private static void assertActor(Map<String, Object> entry, String user) {
        assertEquals("REFUSED", entry.get("outcome"), entry.toString());
        assertEquals(user, entry.get("authenticatedUser"), entry.toString());
        assertEquals(user, entry.get("executingUser"), entry.toString());
        assertEquals("native", entry.get("provider"), entry.toString());
        assertNotEquals("unknown", entry.get("principalId"), entry.toString());
        assertEquals("neo4j", entry.get("database"), entry.toString());
        assertTrue(String.valueOf(entry.get("connectionId")).startsWith("bolt-"), entry.toString());
        assertTrue(String.valueOf(entry.get("source")).startsWith("bolt "), entry.toString());
        assertTrue(String.valueOf(entry.get("transactionId")).matches("neo4j-transaction-\\d+"), entry.toString());
    }

    /**
     * The next statement of a transaction whose admitted time is over does not start. Nothing about the user's
     * authorization changed, and the line says so: it is not one of an ended authorization.
     */
    @Test
    void aStatementAfterTheAdmittedTimeOfItsTransactionHasOneRefusalLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = unmonitored(log);
                var driver = driver(fixture, fixture.reader("analyst"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction(
                            TransactionConfig.builder().withTimeout(TIMEOUT).build())) {
                long started = System.nanoTime();
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                waitOut(started);
                var refused = assertThrows(Neo4jException.class, () -> open.run(
                                "MATCH (n:Marker {secret: 'statement-canary'}) RETURN count(n)")
                        .consume());
                assertEquals("Neo.ClientError.Security.Unauthorized", refused.code(), refused.toString());
            }
            settle(fixture, log);
            var entries = reasoned(log, "analyst", "ADMITTED_TIME_OVER");
            assertEquals(1, entries.size(), log.text());
            assertEquals(entries, refusals(log, "analyst"), log.text());
            assertEquals(List.of(), ended(log, "analyst"), log.text());
            var entry = entries.get(0);
            assertEquals("STATEMENT", entry.get("action"), entry.toString());
            assertEquals("database:neo4j", entry.get("resource"), entry.toString());
            assertActor(entry, "analyst");
            String line = log.await("[analyst:analyst]", "outcome=REFUSED reason=ADMITTED_TIME_OVER");
            assertTrue(line.startsWith("WARN "), line);
            assertFalse(log.text().contains("statement-canary") || log.text().contains(PASSWORD), log.text());
        }
    }

    /** The same transaction, whose next request is its COMMIT: nothing is committed, and the refusal has its line. */
    @Test
    void aCommitAfterTheAdmittedTimeOfItsTransactionHasOneRefusalLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = unmonitored(log);
                var driver = driver(fixture, fixture.reader("committer"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction(
                            TransactionConfig.builder().withTimeout(TIMEOUT).build())) {
                long started = System.nanoTime();
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                waitOut(started);
                var refused = assertThrows(Neo4jException.class, open::commit);
                assertEquals("Neo.ClientError.Security.Unauthorized", refused.code(), refused.toString());
            }
            settle(fixture, log);
            var entries = reasoned(log, "committer", "ADMITTED_TIME_OVER");
            assertEquals(1, entries.size(), log.text());
            assertEquals(entries, refusals(log, "committer"), log.text());
            assertEquals(List.of(), ended(log, "committer"), log.text());
            assertEquals("COMMIT", entries.get(0).get("action"), entries.toString());
            assertEquals("database:neo4j", entries.get(0).get("resource"), entries.toString());
            assertActor(entries.get(0), "committer");
        }
    }

    /**
     * A release that is turned away while a policy change that concerns the user is still committing can be
     * retried: its line says so, and does not say that the authorization ended. The line is the only one of its
     * kind for the transaction, and it leaves the line of an ended authorization unused. (Over Bolt the host ends
     * the transaction of the failed PULL itself, so no client can show that second line; the transaction's own
     * lease is asked instead.)
     */
    @Test
    void aResultTurnedAwayByAPendingPolicyChangeIsNotLoggedAsEnded(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        var publishing = new Gate(-1);
        var armed = new AtomicBoolean();
        var leases = java.util.Collections.synchronizedList(new ArrayList<AuthorizationLease>());
        var lifecycle = new AuthorizationLifecycle() {
            @Override
            public void initialized(AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("waiting")) leases.add(lease);
            }

            @Override
            public void commitPermitted(AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("neo4j") && armed.compareAndSet(true, false))
                    publishing.pause();
            }
        };
        try (var fixture = new Fixture(
                        lifecycle, Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()));
                var driver = driver(fixture, fixture.reader("waiting"))) {
            fixture.system("CREATE ROLE bystander");
            var policy = new Thread(() -> fixture.system("GRANT ROLE bystander TO waiting"));
            var gate = new Gate(1003);
            Hold.gate.set(gate);
            var outcome = ResultReleaseIntegrationTest.whileHeld(
                    gate,
                    () -> {
                        armed.set(true);
                        policy.start();
                        try {
                            publishing.awaitEntry();
                        } catch (InterruptedException failure) {
                            throw new IllegalStateException(failure);
                        }
                    },
                    received -> stream(driver, received));
            publishing.release.countDown();
            policy.join(WaitLimit.MILLIS);
            ResultReleaseIntegrationTest.assertRefusedAfter(outcome, List.of(1001L, 1002L));
            assertEquals(
                    "Neo.TransientError.Transaction.Outdated", outcome.failure().code());
            settle(fixture, log);
            assertEquals(List.of(), ended(log, "waiting"), log.text());
            var pending = refusals(log, "waiting");
            assertEquals(1, pending.size(), log.text());
            assertEquals("RESULT_RELEASE", pending.get(0).get("action"), pending.toString());
            assertEquals("POLICY_CHANGE_PENDING", pending.get(0).get("reason"), pending.toString());
            var turnedAway = List.copyOf(leases).stream()
                    .filter(lease -> !lease.firstLine(AuthorizationLease.POLICY_CHANGE_PENDING))
                    .toList();
            assertEquals(1, turnedAway.size(), "one transaction of the user wrote the line");
            assertTrue(
                    turnedAway.get(0).firstLine(AuthorizationLease.AUTHORIZATION_ENDED),
                    "the line of a release to retry used up the line of an ended authorization");
        }
    }

    /** An explicit transaction that reads the held stream two records at a time. */
    private static void stream(Driver driver, List<Long> received) {
        try (var session = driver.session(SessionConfig.builder()
                        .withDatabase("neo4j")
                        .withFetchSize(2)
                        .build());
                var transaction = session.beginTransaction()) {
            var result = transaction.run(ResultReleaseIntegrationTest.STREAM);
            while (result.hasNext()) received.add(result.next().get("x").asLong());
            transaction.commit();
        }
    }

    /**
     * The role is revoked while a row of the result is held inside the PULL. The server terminates the
     * transaction, and that line is the transaction's one line: the release refused afterwards adds none.
     */
    @Test
    void aResultThatIsNoLongerReleasedAfterTheRoleWasRevokedHasOneRefusalLine(@TempDir Path directory)
            throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("streamer"))) {
            var gate = new Gate(1003);
            Hold.gate.set(gate);
            var outcome = ResultReleaseIntegrationTest.whileHeld(
                    gate,
                    () -> fixture.system("REVOKE ROLE reader FROM streamer"),
                    received -> stream(driver, received));
            ResultReleaseIntegrationTest.assertRefusedAfter(outcome, List.of(1001L, 1002L));
            settle(fixture, log);
            var entries = refusals(log, "streamer");
            assertEquals(1, entries.size(), log.text());
            var entry = entries.get(0);
            assertTermination(entry, "streamer");
            assertTrue(String.valueOf(entry.get("queryId")).matches("query-\\d+"), entry.toString());
        }
    }

    /** The stream is idle between two PULLs when the role is revoked; the next PULL is the refused request. */
    @Test
    void aPullAfterTheRoleWasRevokedBetweenTwoPullsHasOneRefusalLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("reader2"))) {
            var received = new ArrayList<Long>();
            Neo4jException refused;
            try (var session = driver.session(SessionConfig.builder()
                            .withDatabase("neo4j")
                            .withFetchSize(2)
                            .build());
                    var transaction = session.beginTransaction()) {
                var result = transaction.run("UNWIND range(1, 100000) AS x RETURN x");
                received.add(result.next().get("x").asLong());
                fixture.system("REVOKE ROLE reader FROM reader2");
                refused = assertThrows(Neo4jException.class, () -> {
                    while (result.hasNext()) received.add(result.next().get("x").asLong());
                });
            }
            assertTrue(
                    List.of(EXPIRED, "Neo.ClientError.Security.Unauthorized").contains(refused.code()),
                    refused.toString());
            assertTrue(received.size() < 100000, "the whole result was released");
            settle(fixture, log);
            var entries = refusals(log, "reader2");
            assertEquals(1, entries.size(), refused + "\n" + log.text());
            assertTermination(entries.get(0), "reader2");
        }
    }

    private static final String COUNT = "MATCH (n:Marker {secret: 'statement-canary'}) RETURN count(n)";

    /**
     * A role is revoked while a transaction is open and idle, on a server with its default transaction monitor.
     * The server terminates the transaction when the change is published; the client's next statement is refused
     * with that termination's status, and the transaction has the one line of its termination.
     */
    @Test
    void aStatementAfterTheRoleWasRevokedFindsItsTransactionTerminatedWithOneLine(@TempDir Path directory)
            throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("revoked"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                fixture.system("REVOKE ROLE reader FROM revoked");
                var refused =
                        assertThrows(Neo4jException.class, () -> open.run(COUNT).consume());
                assertEquals(EXPIRED, refused.code(), refused.toString());
            }
            settle(fixture, log);
            var entries = refusals(log, "revoked");
            assertEquals(1, entries.size(), log.text());
            assertTermination(entries.get(0), "revoked");
            String line = log.await(
                    "[revoked:revoked]",
                    "action=TRANSACTION_TERMINATED resource=database:neo4j outcome=REFUSED reason=AUTHORIZATION_ENDED");
            assertTrue(line.startsWith("WARN "), line);
            assertFalse(log.text().contains("statement-canary") || log.text().contains(PASSWORD), log.text());
        }
    }

    /** The same, where the client's next request is its COMMIT. */
    @Test
    void aCommitAfterTheRoleWasRevokedFindsItsTransactionTerminatedWithOneLine(@TempDir Path directory)
            throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("leaver"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                fixture.system("REVOKE ROLE reader FROM leaver");
                var refused = assertThrows(Neo4jException.class, open::commit);
                assertEquals(EXPIRED, refused.code(), refused.toString());
            }
            settle(fixture, log);
            var entries = refusals(log, "leaver");
            assertEquals(1, entries.size(), log.text());
            assertTermination(entries.get(0), "leaver");
        }
    }

    /**
     * The line is a warning. A security log that leaves out everything below WARN still has it, and has no INFO
     * entry beside it.
     */
    @Test
    void aSecurityLogThatWritesWarningsOnlyStillHasTheTerminationLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"), "WARN");
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("quiet"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                fixture.system("REVOKE ROLE reader FROM quiet");
                var refused =
                        assertThrows(Neo4jException.class, () -> open.run(COUNT).consume());
                assertEquals(EXPIRED, refused.code(), refused.toString());
            }
            String line = log.await(
                    "[quiet:quiet]",
                    "action=TRANSACTION_TERMINATED resource=database:neo4j outcome=REFUSED reason=AUTHORIZATION_ENDED");
            assertTrue(line.startsWith("WARN "), line);
            assertEquals(1, log.matching("action=TRANSACTION_TERMINATED").size(), log.text());
            assertFalse(log.lines().stream().anyMatch(each -> each.startsWith("INFO ")), log.text());
        }
    }

    /**
     * The role is revoked while the commit is under way: after the commit read its termination mark and before its
     * final permission. The authorization refuses the commit, which is answered as the terminated transaction it
     * is, and the transaction still has one line.
     */
    @Test
    void aCommitThatARevocationEndsAfterItsTerminationCheckHasOneLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        var armed = new AtomicBoolean();
        var revoke = new AtomicReference<Runnable>();
        var lifecycle = new AuthorizationLifecycle() {
            @Override
            public void initialized(AuthorizationLease lease) {}

            @Override
            public void beforeCommitPermission(AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("leaver") && armed.compareAndSet(true, false))
                    revoke.get().run();
            }
        };
        try (var fixture = new Fixture(
                        lifecycle, Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()));
                var driver = driver(fixture, fixture.reader("leaver"))) {
            revoke.set(() -> fixture.system("REVOKE ROLE reader FROM leaver"));
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                armed.set(true);
                var refused = assertThrows(Neo4jException.class, open::commit);
                assertFalse(armed.get(), "the role must be revoked inside the commit");
                assertEquals(EXPIRED, refused.code(), refused.toString());
                assertTrue(refused.getMessage().contains("CANCELLED_BEFORE_EFFECT"), refused.toString());
            }
            settle(fixture, log);
            var entries = refusals(log, "leaver");
            assertEquals(1, entries.size(), log.text());
            assertTermination(entries.get(0), "leaver");
        }
    }

    /**
     * The role is revoked while a transaction is open, and the client's next statement arrives after the change
     * ended the authorization and before the server's termination reached the transaction. The authorization
     * itself refuses the statement, which is answered as the terminated transaction it is about to be, and the
     * transaction has one line: the statement's.
     */
    @Test
    void aStatementBetweenARevocationAndItsTerminationIsAnsweredAsTerminatedWithOneLine(@TempDir Path directory)
            throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        var armed = new AtomicBoolean();
        var beforeSignal = new Gate(-1);
        var lifecycle = new AuthorizationLifecycle() {
            @Override
            public void initialized(AuthorizationLease lease) {}

            @Override
            public void beforePolicyTerminationSignal(AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("early") && armed.compareAndSet(true, false))
                    beforeSignal.pause();
            }
        };
        try (var fixture = new Fixture(
                        lifecycle, Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()));
                var driver = driver(fixture, fixture.reader("early"))) {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                var revocation = new Thread(() -> fixture.system("REVOKE ROLE reader FROM early"));
                armed.set(true);
                revocation.start();
                try {
                    beforeSignal.awaitEntry("the revocation must reach the termination signal of the open transaction");
                    var refused = assertThrows(
                            Neo4jException.class, () -> open.run(COUNT).consume());
                    assertEquals(EXPIRED, refused.code(), refused.toString());
                } finally {
                    beforeSignal.release.countDown();
                    revocation.join(WaitLimit.MILLIS);
                }
                assertFalse(armed.get(), "the policy change must reach the termination signal");
                assertFalse(revocation.isAlive(), "the revocation must return after its signal");
            }
            settle(fixture, log);
            var entries = refusals(log, "early");
            assertEquals(1, entries.size(), log.text());
            var entry = entries.get(0);
            assertEquals("STATEMENT", entry.get("action"), entry.toString());
            assertEquals("AUTHORIZATION_ENDED", entry.get("reason"), entry.toString());
            assertEquals("database:neo4j", entry.get("resource"), entry.toString());
            assertActor(entry, "early");
            assertFalse(log.text().contains("statement-canary") || log.text().contains(PASSWORD), log.text());
        }
    }

    /**
     * A user changes their own password in an explicit transaction. The change ends the transaction's own
     * authorization without a termination, so the transaction's next statement is refused by the authorization
     * itself: it is answered as a terminated transaction, and the transaction has one line, the statement's.
     */
    @Test
    void aStatementAfterTheTransactionsOwnPasswordChangeIsAnsweredAsTerminatedWithOneLine(@TempDir Path directory)
            throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("changer"))) {
            try (var session = driver.session(SessionConfig.forDatabase("system"));
                    var open = session.beginTransaction()) {
                open.run("ALTER CURRENT USER SET PASSWORD FROM $old TO 'changed-password-123'", Map.of("old", PASSWORD))
                        .consume();
                var refused = assertThrows(Neo4jException.class, () -> open.run("SHOW CURRENT USER")
                        .consume());
                assertEquals(EXPIRED, refused.code(), refused.toString());
            }
            settle(fixture, log);
            var entries = refusals(log, "changer");
            assertEquals(1, entries.size(), log.text());
            var entry = entries.get(0);
            assertEquals("STATEMENT", entry.get("action"), entry.toString());
            assertEquals("AUTHORIZATION_ENDED", entry.get("reason"), entry.toString());
            assertEquals("database:system", entry.get("resource"), entry.toString());
            assertFalse(
                    log.text().contains("changed-password-123") || log.text().contains(PASSWORD), log.text());
        }
    }

    /**
     * Three open transactions of the user whose role is revoked have three lines, one for each transaction. The
     * open transaction of a user the change does not concern goes on and has none.
     */
    @Test
    void everyOpenTransactionOfTheUserHasItsLineAndAnotherUsersHasNone(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("several"))) {
            fixture.system("CREATE ROLE onlooker");
            fixture.system("GRANT ACCESS ON DATABASE neo4j TO onlooker");
            fixture.system("GRANT MATCH {*} ON GRAPH neo4j TO onlooker");
            fixture.system("CREATE USER bystander SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.system("GRANT ROLE onlooker TO bystander");
            var sessions = new ArrayList<org.neo4j.driver.Session>();
            var open = new ArrayList<org.neo4j.driver.Transaction>();
            try (var other = driver(fixture, "bystander");
                    var session = other.session(SessionConfig.forDatabase("neo4j"));
                    var unaffected = session.beginTransaction()) {
                assertEquals(
                        1, unaffected.run("RETURN 1 AS one").single().get(0).asLong());
                try {
                    for (int index = 0; index < 3; index++) {
                        sessions.add(driver.session(SessionConfig.forDatabase("neo4j")));
                        open.add(sessions.get(index).beginTransaction());
                        assertEquals(
                                1,
                                open.get(index)
                                        .run("RETURN 1 AS one")
                                        .single()
                                        .get(0)
                                        .asLong());
                    }
                    fixture.system("REVOKE ROLE reader FROM several");
                    for (var transaction : open) {
                        var refused = assertThrows(
                                Neo4jException.class,
                                () -> transaction.run(COUNT).consume());
                        assertEquals(EXPIRED, refused.code(), refused.toString());
                    }
                } finally {
                    for (var transaction : open) transaction.close();
                    for (var each : sessions) each.close();
                }
                assertEquals(0, unaffected.run(COUNT).single().get(0).asLong());
                unaffected.commit();
            }
            settle(fixture, log);
            var entries = refusals(log, "several");
            assertEquals(3, entries.size(), log.text());
            for (var entry : entries) assertTermination(entry, "several");
            assertEquals(
                    3,
                    entries.stream()
                            .map(entry -> entry.get("transactionId"))
                            .distinct()
                            .count(),
                    log.text());
            assertEquals(List.of(), refusals(log, "bystander"), log.text());
            assertEquals(
                    3,
                    log.actionEvents().stream()
                            .filter(event -> "TRANSACTION_TERMINATED".equals(event.get("action")))
                            .count(),
                    log.text());
        }
    }

    /**
     * A transaction that the default transaction monitor ends at its timeout is not one whose authorization
     * ended: the security log has no line for it.
     */
    @Test
    void aTransactionEndedAtItsTimeoutByTheMonitorHasNoLine(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        try (var fixture = fixture(log);
                var driver = driver(fixture, fixture.reader("patient"))) {
            Duration interval = fixture.server.config().get(GraphDatabaseSettings.transaction_monitor_check_interval);
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction(
                            TransactionConfig.builder().withTimeout(TIMEOUT).build())) {
                long started = System.nanoTime();
                assertEquals(1, open.run("RETURN 1 AS one").single().get(0).asLong());
                // Past the timeout and two rounds of the monitor: the monitor has ended the transaction.
                waitOut(started + 2 * interval.toNanos());
                var refused =
                        assertThrows(Neo4jException.class, () -> open.run(COUNT).consume());
                assertTrue(
                        refused.code().startsWith("Neo.ClientError.Transaction.TransactionTimedOut"),
                        refused.toString());
            }
            settle(fixture, log);
            assertEquals(List.of(), refusals(log, "patient"), log.text());
            assertFalse(log.text().contains("TRANSACTION_TERMINATED"), log.text());
            assertFalse(log.text().contains("AUTHORIZATION_ENDED"), log.text());
        }
    }

    /**
     * The role is revoked after the transaction's commit returned and before the commit is acknowledged: an event
     * listener that runs after the commit publishes the change and then fails with the status of an ended
     * authorization. The client is told that the commit completed, and the security log does not call it refused.
     */
    @Test
    void aCommitThatCompletedBeforeItsAuthorizationEndedIsNotLoggedAsRefused(@TempDir Path directory) throws Exception {
        var log = SecurityLogFile.in(directory.resolve("logs"));
        var armed = new AtomicBoolean();
        var committing = new AtomicReference<AuthorizationLease>();
        var published = new AtomicReference<String>();
        var lifecycle = new AuthorizationLifecycle() {
            @Override
            public void initialized(AuthorizationLease lease) {}

            @Override
            public void commitPermitted(AuthorizationLease lease) {
                if (armed.get() && lease.origin().executingUser().equals("writer")) committing.set(lease);
            }
        };
        try (var fixture = new Fixture(
                        lifecycle, Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()));
                var driver = driver(fixture, fixture.reader("writer"))) {
            fixture.system("GRANT ROLE publisher TO writer");
            fixture.server
                    .databaseManagementService()
                    .registerTransactionEventListener("neo4j", new TransactionEventListenerAdapter<Void>() {
                        @Override
                        public void afterCommit(TransactionData data, Void state, GraphDatabaseService database) {
                            if (!armed.compareAndSet(true, false)) return;
                            fixture.system("REVOKE ROLE publisher FROM writer");
                            published.set(committing.get().endReason());
                            throw AuthorizationViolationException.permissionDeniedUnauthorized();
                        }
                    });
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                open.run("CREATE ()").consume();
                armed.set(true);
                var failure = assertThrows(Neo4jException.class, open::commit);
                assertTrue(failure.getMessage().contains("COMMITTED_BUT_UNACKNOWLEDGED"), failure.toString());
                assertTrue(failure.getMessage().contains("(CHANGED)"), failure.toString());
            }
            assertEquals("AUTHORIZATION_ENDED", published.get(), "the revoke reached the committing transaction");
            try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1,
                        session.run("MATCH (n) RETURN count(n)").single().get(0).asLong());
            }
            settle(fixture, log);
            assertEquals(List.of(), refusals(log, "writer"), log.text());
        }
    }
}
