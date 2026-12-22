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

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;

/** Result release after authority changes, observed through authenticated Bolt and HTTP clients. */
class ResultReleaseIntegrationTest {
    private static final String PASSWORD = "release-password-123";

    /** A real user function whose evaluation of one chosen row waits for the test, inside the PULL. */
    public static final class Hold {
        static final AtomicReference<Gate> gate = new AtomicReference<>();

        @org.neo4j.procedure.UserFunction(name = "release.hold")
        public long hold(@org.neo4j.procedure.Name("value") long value) {
            var armed = gate.get();
            if (armed != null && armed.row == value && gate.compareAndSet(armed, null)) armed.pause();
            return value;
        }
    }

    static final class Gate {
        final long row;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        Gate(long row) {
            this.row = row;
        }

        void pause() {
            entered.countDown();
            try {
                if (!release.await(2 * WaitLimit.SECONDS, TimeUnit.SECONDS))
                    throw new IllegalStateException("Release gate timed out");
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure);
            }
        }

        void awaitEntry() throws InterruptedException {
            awaitEntry("The stream must reach the held row");
        }

        void awaitEntry(String failure) throws InterruptedException {
            assertTrue(entered.await(WaitLimit.SECONDS, TimeUnit.SECONDS), failure);
        }
    }

    @AfterEach
    void disarm() {
        Hold.gate.set(null);
    }

    /** Values chosen so that a JSON body can be searched for exactly which rows were released. */
    static final String STREAM = "UNWIND range(1001, 1006) AS x RETURN release.hold(x) AS x";

    private static final String MATERIALIZED =
            "UNWIND range(1001, 1006) AS x WITH release.hold(x) AS x ORDER BY x DESC RETURN x";

    record Outcome(List<Long> received, Neo4jException failure) {}

    /** A client read that adds each received {@code x} to the list; a refusal ends it. */
    interface Read {
        void into(List<Long> received);
    }

    /**
     * Runs {@code read} on a client thread until {@code held} pauses it, runs {@code whileHeld}, resumes the stream
     * and returns what reached the client.
     */
    static Outcome whileHeld(Gate held, Runnable whileHeld, Read read) throws Exception {
        var received = java.util.Collections.synchronizedList(new ArrayList<Long>());
        var failure = new AtomicReference<Neo4jException>();
        var reader = new Thread(() -> {
            try {
                read.into(received);
            } catch (Neo4jException refused) {
                failure.set(refused);
            }
        });
        reader.start();
        held.awaitEntry();
        whileHeld.run();
        held.release.countDown();
        reader.join(WaitLimit.MILLIS);
        assertFalse(reader.isAlive(), "The stream must finish");
        return new Outcome(List.copyOf(received), failure.get());
    }

    /** An explicit transaction whose PULL evaluates {@code release.hold}; {@code gate} pauses the chosen row. */
    private static Outcome stream(
            org.neo4j.driver.Driver driver,
            String query,
            long fetchSize,
            java.time.Duration timeout,
            Gate gate,
            Runnable whileHeld)
            throws Exception {
        Hold.gate.set(gate);
        return whileHeld(gate, whileHeld, received -> {
            try (var session = driver.session(SessionConfig.builder()
                    .withDatabase("neo4j")
                    .withFetchSize(fetchSize)
                    .build())) {
                var config = timeout == null
                        ? org.neo4j.driver.TransactionConfig.empty()
                        : org.neo4j.driver.TransactionConfig.builder()
                                .withTimeout(timeout)
                                .build();
                try (var transaction = session.beginTransaction(config)) {
                    var result = transaction.run(query);
                    while (result.hasNext()) received.add(result.next().get("x").asLong());
                    transaction.commit();
                }
            }
        });
    }

    /** An auto-commit PULL-all of the six rows, including its summary. */
    private static Read pullAll(org.neo4j.driver.Driver driver) {
        return received -> {
            try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                var result = session.run("UNWIND range(1001, 1006) AS x RETURN x");
                while (result.hasNext()) received.add(result.next().get("x").asLong());
                result.consume();
            }
        };
    }

    static void assertRefusedAfter(Outcome outcome, List<Long> expected) {
        assertEquals(expected, outcome.received());
        assertNotNull(outcome.failure(), "Records produced after authority ended must not be released");
        String message = outcome.failure().getMessage();
        assertTrue(message.contains("OUTPUT_RELEASE_REFUSED"), message);
        assertTrue(message.contains("earlier records released: " + expected.size()), message);
        assertTrue(message.contains("not retracted"), message);
    }

    /**
     * A materialized result evaluates every row before its first record is released: revocation while the last
     * input row is held leaves the whole sorted result unreleased.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} fetch={1}")
    @org.junit.jupiter.params.provider.CsvSource({"stream,10", "stream,2", "stream,-1", "materialized,-1"})
    void boltPullReleasesNoRecordProducedAfterRevocationAndKeepsEarlierRecords(String shape, long fetchSize)
            throws Exception {
        try (var fixture = new Fixture();
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            boolean materialized = shape.equals("materialized");
            var outcome = stream(
                    driver,
                    materialized ? MATERIALIZED : STREAM,
                    fetchSize,
                    null,
                    new Gate(materialized ? 1006 : 1003),
                    () -> fixture.system("REVOKE ROLE reader FROM streamer"));
            assertRefusedAfter(outcome, materialized ? List.of() : List.of(1001L, 1002L));
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized", outcome.failure().code());
        }
    }

    /**
     * A policy change ends the work of the users whose authority it can reduce, and nobody else's: another user's
     * own password change and a role nobody holds leave this reader's in-flight stream running.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"own-password-change", "unrelated-role"})
    void anUnrelatedPolicyPublicationLeavesAnotherUsersInFlightStreamRunning(String publication) throws Exception {
        try (var fixture = new Fixture();
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            fixture.reader("bystander");
            var outcome = stream(driver, STREAM, 10, null, new Gate(1003), () -> {
                if (publication.equals("unrelated-role")) {
                    fixture.system("CREATE ROLE unrelated");
                    return;
                }
                try (var bystander = GraphDatabase.driver(
                                fixture.server.boltURI(), AuthTokens.basic("bystander", PASSWORD));
                        var session = bystander.session(SessionConfig.forDatabase("system"))) {
                    session.run(
                                    "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                                    Map.of("old", PASSWORD, "new", PASSWORD + "-renewed"))
                            .consume();
                }
            });
            assertNull(outcome.failure(), () -> String.valueOf(outcome.failure()));
            assertEquals(List.of(1001L, 1002L, 1003L, 1004L, 1005L, 1006L), outcome.received());
        }
    }

    /**
     * The transaction deadline is checked at release itself: the kernel's timeout monitor is set to an
     * hour, so no termination signal exists and only the release check can stop the stream.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0} fetch={1}")
    @org.junit.jupiter.params.provider.CsvSource({"stream,10", "stream,2", "stream,-1", "materialized,-1"})
    void boltPullReleasesNoRecordAfterTheAdmittedDeadlineWithoutATerminationSignal(String shape, long fetchSize)
            throws Exception {
        try (var fixture = new Fixture(
                        org.dozerdb.security.AuthorizationLifecycle.NONE,
                        Map.of(
                                GraphDatabaseSettings.transaction_monitor_check_interval,
                                java.time.Duration.ofHours(1)));
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            boolean materialized = shape.equals("materialized");
            // Not a wait limit: the admitted transaction timeout under test, which the test waits out below.
            var timeout = java.time.Duration.ofSeconds(3);
            long started = System.nanoTime();
            var outcome = stream(
                    driver,
                    materialized ? MATERIALIZED : STREAM,
                    fetchSize,
                    timeout,
                    new Gate(materialized ? 1006 : 1003),
                    () -> {
                        // Wait out the admitted transaction timeout while the row is held.
                        long until = started + timeout.toNanos() + TimeUnit.MILLISECONDS.toNanos(750);
                        for (long left; (left = until - System.nanoTime()) > 0; )
                            java.util.concurrent.locks.LockSupport.parkNanos(left);
                    });
            assertRefusedAfter(outcome, materialized ? List.of() : List.of(1001L, 1002L));
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized", outcome.failure().code());
        }
    }

    @Test
    void aRecordPermittedBeforeRevocationIsReleasedAndTheNextIsNot() throws Exception {
        var paused = new Gate(-1);
        var permits = new java.util.concurrent.atomic.AtomicInteger();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void outputPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("streamer") && permits.incrementAndGet() == 3) paused.pause();
            }
        };
        try (var fixture = new Fixture(lifecycle, Map.of());
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            var outcome = whileHeld(paused, () -> fixture.system("REVOKE ROLE reader FROM streamer"), pullAll(driver));
            // The third record was permitted before the revocation was ordered: it is released, the fourth is not.
            assertRefusedAfter(outcome, List.of(1001L, 1002L, 1003L));
        }
    }

    /** Counters, notifications and plans follow the last record; they are one more release unit. */
    @Test
    void theResultSummaryIsNotReleasedAfterRevocationFollowingTheLastRecord() throws Exception {
        var paused = new Gate(-1);
        var permits = new java.util.concurrent.atomic.AtomicInteger();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void outputPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("streamer") && permits.incrementAndGet() == 6) paused.pause();
            }
        };
        try (var fixture = new Fixture(lifecycle, Map.of());
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            var outcome = whileHeld(paused, () -> fixture.system("REVOKE ROLE reader FROM streamer"), pullAll(driver));
            assertEquals(List.of(1001L, 1002L, 1003L, 1004L, 1005L, 1006L), outcome.received());
            assertNotNull(outcome.failure(), "The summary must not be released after revocation");
            String message = outcome.failure().getMessage();
            assertTrue(message.contains("OUTPUT_RELEASE_REFUSED"), message);
            assertTrue(message.contains("the result summary"), message);
            assertTrue(message.contains("earlier records released: 6"), message);
        }
    }

    /** A pending policy reservation is the ordering point for output, as it is for final commit permission. */
    @Test
    void aPendingPolicyPublicationRefusesReleaseBeforeItCompletes() throws Exception {
        var publishing = new Gate(-1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("neo4j") && armed.compareAndSet(true, false))
                    publishing.pause();
            }
        };
        try (var fixture = new Fixture(lifecycle, Map.of());
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            fixture.system("CREATE ROLE bystander");
            var policy = new Thread(() -> fixture.system("GRANT ROLE bystander TO streamer"));
            var outcome = stream(driver, STREAM, 10, null, new Gate(1003), () -> {
                armed.set(true);
                policy.start();
                try {
                    publishing.awaitEntry();
                } catch (InterruptedException failure) {
                    throw new IllegalStateException(failure);
                }
                // The held row is released while the reservation is pending; the policy finishes afterwards.
            });
            publishing.release.countDown();
            policy.join(WaitLimit.MILLIS);
            assertRefusedAfter(outcome, List.of(1001L, 1002L));
            assertEquals(
                    "Neo.TransientError.Transaction.Outdated", outcome.failure().code());
        }
    }

    /**
     * A pending policy change that does not concern the streaming user holds back none of its records: the whole
     * stream reaches the client while the change is still committing.
     */
    @Test
    void aPendingPolicyPublicationThatDoesNotConcernTheStreamingUserReleasesItsRecords() throws Exception {
        var publishing = new Gate(-1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("neo4j") && armed.compareAndSet(true, false))
                    publishing.pause();
            }
        };
        try (var fixture = new Fixture(lifecycle, Map.of());
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("streamer"), PASSWORD))) {
            fixture.reader("watcher");
            fixture.system("CREATE ROLE bystander");
            var policy = new Thread(() -> fixture.system("GRANT ROLE bystander TO watcher"));
            try {
                var outcome = stream(driver, STREAM, 10, null, new Gate(1003), () -> {
                    armed.set(true);
                    policy.start();
                    try {
                        publishing.awaitEntry();
                    } catch (InterruptedException failure) {
                        throw new IllegalStateException(failure);
                    }
                });
                boolean stillPending = policy.isAlive();
                assertNull(outcome.failure(), () -> String.valueOf(outcome.failure()));
                assertEquals(List.of(1001L, 1002L, 1003L, 1004L, 1005L, 1006L), outcome.received());
                assertTrue(stillPending, "the policy change was no longer pending when the stream ended");
            } finally {
                publishing.release.countDown();
                policy.join(WaitLimit.MILLIS);
            }
        }
    }

    /**
     * While a policy change is committing, a login over HTTP that does not succeed tells its client nothing about
     * the name it used. A wrong password for a user the server remembers, any password for a user it has not
     * authorized before and a name that is no user get the same response and the same security log entry. The
     * remembered user, whom the change does not concern, still logs in with the right password and reads.
     */
    @Test
    void anHttpLoginRefusedWhileAPolicyChangeIsPendingDoesNotTellWhetherTheNameExists(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var log = org.dozerdb.security.SecurityLogFile.in(home.resolve("logs"));
        var publishing = new Gate(-1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            @Override
            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.origin().executingUser().equals("neo4j") && armed.compareAndSet(true, false))
                    publishing.pause();
            }
        };
        try (var fixture =
                new Fixture(lifecycle, Map.of(GraphDatabaseSettings.server_logging_config_path, log.configuration()))) {
            for (var name : List.of("known", "unread", "unseen", "watcher")) fixture.reader(name);
            fixture.system("CREATE ROLE bystander");
            var uri = fixture.server.httpURI().resolve("db/neo4j/tx/commit");
            String body = "{\"statements\":[{\"statement\":\"RETURN 1\"}]}";
            // The server has authorized this user before; the other names it has never read.
            var outside = post(uri, "known", PASSWORD, body);
            assertEquals(200, outside.statusCode(), outside.body());
            var policy = new Thread(() -> fixture.system("GRANT ROLE bystander TO watcher"));
            var refused = new java.util.LinkedHashMap<String, String>();
            try {
                armed.set(true);
                policy.start();
                publishing.awaitEntry();
                // These requests carry no body: the server answers a refused login without reading one, and whether
                // an unread body has arrived by then decides if it closes the connection, whatever the name.
                refused.put("known", told(post(uri, "known", "wrong-password-123", "")));
                refused.put("unread", told(post(uri, "unread", "wrong-password-123", "")));
                refused.put("unseen", told(post(uri, "unseen", PASSWORD, "")));
                refused.put("ghost", told(post(uri, "ghost", "wrong-password-123", "")));
                var admitted = post(uri, "known", PASSWORD, body);
                boolean stillPending = policy.isAlive();
                assertEquals(200, admitted.statusCode(), admitted.body());
                assertFalse(admitted.body().contains("\"code\""), admitted.body());
                assertTrue(stillPending, "the policy change was no longer pending when the logins ended");
            } finally {
                publishing.release.countDown();
                policy.join(WaitLimit.MILLIS);
            }
            assertTrue(refused.get("ghost").startsWith("502 "), refused.get("ghost"));
            assertTrue(
                    refused.get("ghost").contains("Neo.TransientError.Security.AuthProviderFailed"),
                    refused.get("ghost"));
            for (var name : refused.keySet()) {
                assertEquals(refused.get("ghost"), refused.get(name), "what the client of " + name + " was told");
                log.await("attemptedUser=" + name, "DENIED");
            }
            var written = new java.util.LinkedHashMap<String, List<Map<String, Object>>>();
            for (var entry : log.entries())
                if (entry.get("dozerdb") instanceof Map<?, ?> event
                        && refused.containsKey(event.get("attemptedUser"))
                        && !"SUCCESS".equals(event.get("outcome"))) {
                    var comparable = new java.util.TreeMap<String, Object>();
                    event.forEach((field, value) -> comparable.put((String) field, value));
                    // What differs between any two logins: the entry, the connection and the name the client sent.
                    for (var own :
                            List.of("eventId", "eventTime", "sequence", "source", "connectionId", "attemptedUser"))
                        comparable.remove(own);
                    written.computeIfAbsent((String) event.get("attemptedUser"), name -> new ArrayList<>())
                            .add(comparable);
                }
            assertEquals(1, written.get("ghost").size(), log.text());
            var ghost = written.get("ghost").get(0);
            assertEquals("TRUST_FAILURE", ghost.get("action"), log.text());
            assertEquals("DENIED", ghost.get("outcome"), log.text());
            assertEquals("PROVIDER_UNAVAILABLE", ghost.get("reason"), log.text());
            for (var name : refused.keySet())
                assertEquals(written.get("ghost"), written.get(name), "the security log entry for " + name);
        }
    }

    /** Everything an HTTP response states but when it was sent: its status, its headers and its body. */
    private static String told(java.net.http.HttpResponse<String> response) {
        var headers = new java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(response.headers().map());
        headers.remove("date");
        return response.statusCode() + " " + headers + " " + response.body();
    }

    private static java.net.http.HttpResponse<String> post(java.net.URI uri, String user, String body)
            throws Exception {
        return post(uri, user, PASSWORD, body);
    }

    private static java.net.http.HttpResponse<String> post(java.net.URI uri, String user, String password, String body)
            throws Exception {
        {
            var client = java.net.http.HttpClient.newHttpClient();
            return client.send(
                    java.net.http.HttpRequest.newBuilder(uri)
                            .header(
                                    "Authorization",
                                    "Basic "
                                            + java.util.Base64.getEncoder()
                                                    .encodeToString((user + ":" + password)
                                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"transactional", "query-api"})
    void enabledHttpRoutesReleaseNoRecordProducedAfterRevocation(String route) throws Exception {
        try (var fixture = new Fixture()) {
            String user = fixture.reader("streamer");
            var gate = new Gate(1003);
            Hold.gate.set(gate);
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            boolean transactional = route.equals("transactional");
            var uri = fixture.server.httpURI().resolve(transactional ? "db/neo4j/tx/commit" : "db/neo4j/query/v2");
            String body = transactional
                    ? mapper.writeValueAsString(Map.of("statements", List.of(Map.of("statement", STREAM))))
                    : mapper.writeValueAsString(Map.of("statement", STREAM));
            var response = new AtomicReference<java.net.http.HttpResponse<String>>();
            var request = new Thread(() -> {
                try {
                    response.set(post(uri, user, body));
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });
            request.start();
            gate.awaitEntry();
            fixture.system("REVOKE ROLE reader FROM streamer");
            gate.release.countDown();
            request.join(WaitLimit.MILLIS);
            assertFalse(request.isAlive());
            String text = response.get().body();
            assertTrue(text.contains("1001") && text.contains("1002"), text);
            for (String later : List.of("1003", "1004", "1005", "1006")) assertFalse(text.contains(later), text);
            assertTrue(text.contains("OUTPUT_RELEASE_REFUSED"), text);
            assertTrue(text.contains("earlier records released: 2"), text);
        }
    }

    private static String connectionOf(org.neo4j.driver.Driver admin, String user) {
        try (var system = admin.session(SessionConfig.forDatabase("system"))) {
            return system.run(
                            "SHOW TRANSACTIONS YIELD username, connectionId WHERE username = $user RETURN connectionId",
                            Map.of("user", user))
                    .single()
                    .get("connectionId")
                    .asString();
        }
    }

    /**
     * Session authentication re-authenticates one pooled Bolt connection (LOGOFF/LOGON) for each borrower.
     * The new borrower carries only its own identity and policy, and a cancellation captured from the
     * previous borrower's transaction is bound to that transaction's sequence.
     */
    @Test
    void pooledConnectionBorrowerChangeCarriesOnlyTheNewIdentityAndAStaleCancellationCannotReachIt() throws Exception {
        var leases = new java.util.concurrent.ConcurrentHashMap<String, org.dozerdb.security.AuthorizationLease>();
        var lifecycle = new org.dozerdb.security.AuthorizationLifecycle() {
            @Override
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {
                if (lease.databaseId() != null) leases.put(lease.origin().executingUser(), lease);
            }
        };
        try (var fixture = new Fixture(lifecycle, Map.of())) {
            fixture.reader("alice");
            fixture.system("CREATE USER bob SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.system("CREATE ROLE access_only");
            fixture.system("GRANT ACCESS ON DATABASE neo4j TO access_only");
            fixture.system("GRANT ROLE access_only TO bob");
            try (var data = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                data.run("CREATE (:Secret {value: 'alice-only'})").consume();
            }
            var count = "MATCH (n:Secret) RETURN count(n) AS n";
            try (var driver = GraphDatabase.driver(
                    fixture.server.boltURI(),
                    AuthTokens.basic("neo4j", PASSWORD),
                    org.neo4j.driver.Config.builder()
                            .withMaxConnectionPoolSize(1)
                            .build())) {
                String connection;
                Runnable staleCancellation;
                long aliceSequence;
                try (var alice = driver.session(
                                org.neo4j.driver.Session.class,
                                SessionConfig.forDatabase("neo4j"),
                                AuthTokens.basic("alice", PASSWORD));
                        var transaction = alice.beginTransaction()) {
                    assertEquals(1, transaction.run(count).single().get("n").asLong());
                    connection = connectionOf(fixture.admin, "alice");
                    var lease = leases.get("alice");
                    staleCancellation = lease.cancellation();
                    aliceSequence = lease.transactionSequence();
                    transaction.commit();
                }
                try (var bob = driver.session(
                                org.neo4j.driver.Session.class,
                                SessionConfig.forDatabase("neo4j"),
                                AuthTokens.basic("bob", PASSWORD));
                        var transaction = bob.beginTransaction()) {
                    assertEquals(0, transaction.run(count).single().get("n").asLong());
                    assertEquals(
                            connection, connectionOf(fixture.admin, "bob"), "One pooled connection, re-authenticated");
                    var lease = leases.get("bob");
                    assertNotEquals(aliceSequence, lease.transactionSequence());
                    assertEquals("bob", lease.origin().authenticatingUser());
                    // A delayed cancellation of the previous borrower's transaction cannot end this one.
                    staleCancellation.run();
                    assertEquals(0, transaction.run(count).single().get("n").asLong());
                    transaction.commit();
                }
                fixture.system("REVOKE ROLE reader FROM alice");
                try (var alice = driver.session(
                        org.neo4j.driver.Session.class,
                        SessionConfig.forDatabase("neo4j"),
                        AuthTokens.basic("alice", PASSWORD))) {
                    // PUBLIC keeps ACCESS; the revoked MATCH no longer reaches the data on this connection.
                    assertEquals(0, alice.run(count).single().get("n").asLong());
                }
                try (var bob = driver.session(
                        org.neo4j.driver.Session.class,
                        SessionConfig.forDatabase("neo4j"),
                        AuthTokens.basic("bob", PASSWORD))) {
                    assertEquals(0, bob.run(count).single().get("n").asLong());
                }
            }
        }
    }

    /**
     * Measured availability, not an ordering claim: how long a healthy streaming reader takes to observe a
     * revocation or a deadline, and how many records already in flight reach it after acknowledgment.
     */
    @Test
    void measuredRevocationAndDeadlineObservationIsRecordedSeparatelyFromOrdering() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.reader("measured");
            var revocation = new ArrayList<long[]>();
            for (int run = 0; run < 5; run++) {
                if (run > 0) fixture.system("GRANT ROLE reader TO measured");
                var received = new java.util.concurrent.atomic.AtomicLong();
                var ended = new java.util.concurrent.atomic.AtomicLong();
                var failure = new AtomicReference<Neo4jException>();
                try (var driver =
                        GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("measured", PASSWORD))) {
                    var reader = new Thread(() -> {
                        try (var session = driver.session(SessionConfig.builder()
                                .withDatabase("neo4j")
                                .withFetchSize(1000)
                                .build())) {
                            var result = session.run("UNWIND range(1, 1000000000) AS x RETURN x");
                            while (result.hasNext()) {
                                result.next();
                                received.incrementAndGet();
                            }
                        } catch (Neo4jException refused) {
                            failure.set(refused);
                        } finally {
                            ended.set(System.nanoTime());
                        }
                    });
                    reader.start();
                    long started = System.nanoTime();
                    while (received.get() < 20_000) {
                        assertTrue(
                                reader.isAlive() && System.nanoTime() - started < WaitLimit.NANOS,
                                "Watchdog only: the reader must stream 20000 records");
                        java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    }
                    fixture.system("REVOKE ROLE reader FROM measured");
                    long acknowledged = System.nanoTime();
                    long atAcknowledgment = received.get();
                    reader.join(WaitLimit.MILLIS);
                    assertFalse(reader.isAlive(), "Watchdog only; not a product bound");
                    assertNotNull(failure.get());
                    revocation.add(new long[] {
                        TimeUnit.NANOSECONDS.toMicros(ended.get() - acknowledged), received.get() - atAcknowledgment
                    });
                }
            }
            var deadline = new ArrayList<long[]>();
            fixture.system("GRANT ROLE reader TO measured");
            for (int run = 0; run < 5; run++) {
                var received = new java.util.concurrent.atomic.AtomicLong();
                var failure = new AtomicReference<Neo4jException>();
                // Not a wait limit: the transaction timeout whose interruption latency this test measures.
                long timeout = TimeUnit.SECONDS.toNanos(1);
                long started;
                long ended;
                try (var driver =
                                GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("measured", PASSWORD));
                        var session = driver.session(SessionConfig.builder()
                                .withDatabase("neo4j")
                                .withFetchSize(1000)
                                .build())) {
                    started = System.nanoTime();
                    try (var transaction = session.beginTransaction(org.neo4j.driver.TransactionConfig.builder()
                            .withTimeout(java.time.Duration.ofNanos(timeout))
                            .build())) {
                        var result = transaction.run("UNWIND range(1, 1000000000) AS x RETURN x");
                        while (result.hasNext()) {
                            result.next();
                            received.incrementAndGet();
                        }
                    } catch (Neo4jException refused) {
                        failure.set(refused);
                    }
                    ended = System.nanoTime();
                }
                assertNotNull(failure.get());
                deadline.add(new long[] {TimeUnit.NANOSECONDS.toMicros(ended - started - timeout), received.get()});
            }
            for (var sample : revocation)
                System.out.println("RESULT-RELEASE-MEASURE revocation ack_to_client_failure_us=" + sample[0]
                        + " records_after_ack=" + sample[1]);
            for (var sample : deadline)
                System.out.println("RESULT-RELEASE-MEASURE deadline begin_plus_timeout_to_client_failure_us="
                        + sample[0] + " records=" + sample[1]);
        }
    }

    /**
     * Measured cost, not a bound: a label scan that reads no property and one that reads four properties of every
     * node, by a reader whose authorization the kernel consults for every row and property, without and with a
     * transaction timeout (with one, each consultation also reads the clock). Only the results are asserted. It
     * builds 200,000 nodes and runs 120 scans, so it runs on request only: set DOZERDB_MEASURE_SCAN_COST=1.
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "DOZERDB_MEASURE_SCAN_COST", matches = "1|true")
    void measuredGraphScanCostUnderALiveAuthorizationIsRecorded() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.reader("scanner");
            int nodes = 200_000;
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                for (int batch = 0; batch < nodes / 10_000; batch++)
                    graph.run("UNWIND range(1, 10000) AS i CREATE (:Row {a: i, b: i, c: i, d: i})")
                            .consume();
            }
            String rows = "MATCH (n:Row) RETURN count(id(n)) AS v";
            String properties = "MATCH (n:Row) RETURN sum(n.a + n.b + n.c + n.d) AS v";
            long expectedSum = (nodes / 10_000) * 4L * (10_000L * 10_001L / 2);
            try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("scanner", PASSWORD));
                    var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                for (var timeout : new java.time.Duration[] {null, java.time.Duration.ofMinutes(10)}) {
                    var config = timeout == null
                            ? org.neo4j.driver.TransactionConfig.empty()
                            : org.neo4j.driver.TransactionConfig.builder()
                                    .withTimeout(timeout)
                                    .build();
                    var rowTimes = new ArrayList<Long>();
                    var propertyTimes = new ArrayList<Long>();
                    for (int run = 0; run < 30; run++) {
                        long started = System.nanoTime();
                        assertEquals(
                                nodes,
                                session.run(rows, config).single().get("v").asLong());
                        long scanned = System.nanoTime();
                        assertEquals(
                                expectedSum,
                                session.run(properties, config)
                                        .single()
                                        .get("v")
                                        .asLong());
                        long read = System.nanoTime();
                        if (run >= 10) {
                            rowTimes.add(scanned - started);
                            propertyTimes.add(read - scanned);
                        }
                    }
                    java.util.Collections.sort(rowTimes);
                    java.util.Collections.sort(propertyTimes);
                    long rowMedian = rowTimes.get(rowTimes.size() / 2);
                    long propertyMedian = propertyTimes.get(propertyTimes.size() / 2);
                    System.out.println("SCAN-COST-MEASURE timeout=" + (timeout == null ? "none" : "10min") + " nodes="
                            + nodes + " row_scan_median_us=" + TimeUnit.NANOSECONDS.toMicros(rowMedian)
                            + " property_scan_median_us=" + TimeUnit.NANOSECONDS.toMicros(propertyMedian)
                            + " ns_per_row=" + rowMedian / nodes
                            + " ns_per_property=" + Math.max(0, propertyMedian - rowMedian) / (4L * nodes)
                            + " row_scan_min_us=" + TimeUnit.NANOSECONDS.toMicros(rowTimes.get(0))
                            + " property_scan_min_us=" + TimeUnit.NANOSECONDS.toMicros(propertyTimes.get(0)));
                }
            }
        }
    }

    static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final org.neo4j.driver.Driver admin;

        Fixture() {
            this(org.dozerdb.security.AuthorizationLifecycle.NONE, Map.of());
        }

        Fixture(
                org.dozerdb.security.AuthorizationLifecycle lifecycle,
                Map<org.neo4j.graphdb.config.Setting<?>, Object> settings) {
            var builder = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
                @Override
                protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                        org.neo4j.configuration.Config config,
                        org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                    var extra = dependencies.dependencies() == null
                            ? new org.neo4j.collection.Dependencies()
                            : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                    extra.satisfyDependency(lifecycle);
                    return super.createNeo(
                            config,
                            org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                    .dependencies(extra));
                }
            }.withFunction(Hold.class).withConfig(GraphDatabaseSettings.auth_enabled, true);
            for (var setting : settings.entrySet()) set(builder, setting.getKey(), setting.getValue());
            server = builder.build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", PASSWORD))
                        .consume();
            } catch (RuntimeException | Error failure) {
                server.close();
                throw failure;
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
        }

        @SuppressWarnings("unchecked")
        private static <T> void set(
                org.neo4j.harness.Neo4jBuilder builder, org.neo4j.graphdb.config.Setting<T> setting, Object value) {
            builder.withConfig(setting, (T) value);
        }

        String reader(String name) {
            system("CREATE USER " + name + " SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            system("GRANT ROLE reader TO " + name);
            return name;
        }

        void system(String statement) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                session.run(statement).consume();
            }
        }

        @Override
        public void close() {
            admin.close();
            server.close();
        }
    }
}
