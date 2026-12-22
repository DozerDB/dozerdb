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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;

/**
 * Many authenticated Bolt sessions read and write while policy changes that reach their authority are published,
 * one after another: a bounded concurrency test of authorization.
 *
 * <p>Eight users of one role loop over a streamed read (15 records while the role may traverse {@code :Secret}, 10
 * while it may not) and a write of a uniquely numbered node, through their own drivers, for the whole test. The
 * administrator publishes twelve changes to that role in a fixed cycle: deny traversal of {@code :Secret}, deny
 * access to the database, revoke the access denial, revoke the traversal denial. After each change commits, the test
 * waits until every user has seen it settled, then publishes the next, so every change is published while the users
 * are working and every user observes every state.
 *
 * <p>What is checked, through the clients only:
 *
 * <ul>
 *   <li>No deadlock: every change commits, every user observes every state, and every worker stops, each within the
 *       shared wait limit (a hang fails with a thread dump).
 *   <li>No lost refusal: a statement that began after a change had committed, with no other change in flight until it
 *       ended, gets exactly the state of that change: the visible records, or {@code Forbidden} while access is
 *       denied. A statement that raced a change gets the state before or after it, or a security or transient
 *       refusal; any other outcome fails the test.
 *   <li>Correct commit outcomes: every write the client was told succeeded is stored, and every write the client was
 *       told was refused (without {@code UNCERTAIN} or {@code COMMITTED_BUT_UNACKNOWLEDGED} in its message) is not.
 * </ul>
 */
class AuthorizationConcurrencyIntegrationTest {
    private static final String PASSWORD = "release-password-123";
    private static final int USERS = 8;
    private static final int CHANGES = 12;
    private static final int ITEMS = 10;
    private static final int SECRETS = 5;

    /** What a member of the role may do after a number of published changes. */
    private enum State {
        BASE,
        SECRET_HIDDEN,
        ACCESS_DENIED;

        static State after(int changes) {
            return switch (changes % 4) {
                case 0 -> BASE;
                case 1, 3 -> SECRET_HIDDEN;
                default -> ACCESS_DENIED;
            };
        }

        static String change(int number) {
            return switch (number % 4) {
                case 1 -> "DENY TRAVERSE ON GRAPH neo4j NODES Secret TO racer";
                case 2 -> "DENY ACCESS ON DATABASE neo4j TO racer";
                case 3 -> "REVOKE DENY ACCESS ON DATABASE neo4j FROM racer";
                default -> "REVOKE DENY TRAVERSE ON GRAPH neo4j NODES Secret FROM racer";
            };
        }

        /** The outcome a read gets in this state: the records it may see, or the refusal. */
        String read() {
            return switch (this) {
                case BASE -> "records " + (ITEMS + SECRETS) + ", secrets " + SECRETS;
                case SECRET_HIDDEN -> "records " + ITEMS + ", secrets 0";
                case ACCESS_DENIED -> FORBIDDEN;
            };
        }

        String write() {
            return this == ACCESS_DENIED ? FORBIDDEN : "written";
        }
    }

    private static final String FORBIDDEN = "Neo.ClientError.Security.Forbidden";
    private static final String READ = "MATCH (n) WHERE n:Item OR n:Secret RETURN n:Secret AS secret";

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"label", "id", "delete", "revision"})
    void runningServerRefusesDestructionOfThePolicyRevision(String edit) {
        try (var fixture = new Fixture();
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("policyreader"), PASSWORD));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var system = fixture.server.databaseManagementService().database("system");
            var label = org.neo4j.graphdb.Label.label("DozerSecurityPolicy");
            assertEquals(1, session.run("RETURN 1").single().get(0).asInt());
            long before;
            try (var tx = system.beginTx()) {
                var state = tx.findNode(label, "id", "native");
                before = ((Number) state.getProperty("revision")).longValue();
                switch (edit) {
                    case "label" -> state.removeLabel(label);
                    case "id" -> state.setProperty("id", "missing");
                    case "delete" -> state.delete();
                    case "revision" -> state.setProperty("revision", before + 10);
                    default -> throw new AssertionError(edit);
                }
                org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, tx::commit);
            }
            try (var tx = system.beginTx()) {
                assertEquals(before, tx.findNode(label, "id", "native").getProperty("revision"));
            }
            assertEquals(1, session.run("RETURN 1").single().get(0).asInt());
            fixture.system("DENY ACCESS ON DATABASE neo4j TO reader");
            var refusal = org.junit.jupiter.api.Assertions.assertThrows(
                    Neo4jException.class, () -> session.run("RETURN 1").consume());
            assertEquals(FORBIDDEN, refusal.code());
        }
    }

    @Test
    void inProcessPrivilegeEditsAndLinkRemovalInvalidateTheNextAdmission() {
        try (var fixture = new Fixture();
                var driver = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(fixture.reader("pooled"), PASSWORD));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var system = fixture.server.databaseManagementService().database("system");
            assertEquals(1, session.run("RETURN 1").single().get(0).asInt());
            // Trusted code can edit an existing privilege or unlink it without deleting its node.
            try (var tx = system.beginTx()) {
                readerAccess(tx).getEndNode().setProperty("access", "DENIED");
                tx.commit();
            }
            var refusal = org.junit.jupiter.api.Assertions.assertThrows(
                    Neo4jException.class, () -> session.run("RETURN 1").consume());
            assertEquals(FORBIDDEN, refusal.code());
            try (var tx = system.beginTx()) {
                readerAccess(tx).delete();
                tx.commit();
            }
            // PUBLIC still grants access to HOME.
            assertEquals(1, session.run("RETURN 1").single().get(0).asInt());
        }
    }

    private static org.neo4j.graphdb.Relationship readerAccess(org.neo4j.graphdb.Transaction tx) {
        var reader = tx.findNode(org.neo4j.graphdb.Label.label("DozerSecurityRole"), "name", "reader");
        try (var links = reader.getRelationships(org.neo4j.graphdb.RelationshipType.withName("DOZER_PRIVILEGE"))) {
            for (var link : links) if (link.getEndNode().getProperty("action").equals("ACCESS")) return link;
        }
        throw new AssertionError("reader has no ACCESS privilege");
    }

    /** Changes the administrator has begun to publish, and those whose commit has returned. */
    private final AtomicInteger started = new AtomicInteger();

    private final AtomicInteger committed = new AtomicInteger();
    /** Per user: the last change it observed settled, in a read and in a write. */
    private final AtomicIntegerArray settledReads = new AtomicIntegerArray(USERS);

    private final AtomicIntegerArray settledWrites = new AtomicIntegerArray(USERS);
    private final AtomicBoolean stop = new AtomicBoolean();
    private final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
    private final Set<Long> told = ConcurrentHashMap.newKeySet();
    private final Set<Long> refused = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> racing = new ConcurrentHashMap<>();
    private final AtomicLong statements = new AtomicLong();

    static class Reads implements org.dozerdb.security.AuthorizationLifecycle {
        final AtomicInteger count = new AtomicInteger();
        private final String user;

        Reads(String user) {
            this.user = user;
        }

        @Override
        public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

        @Override
        public void nativePolicyRead(String name) {
            if (name.equals(user)) count.incrementAndGet();
        }
    }

    // A session can borrow another connection. Its fresh login would add two identity reads to admission.
    private static Driver singleConnection(Fixture fixture, String name) {
        return GraphDatabase.driver(
                fixture.server.boltURI(),
                AuthTokens.basic(name, PASSWORD),
                org.neo4j.driver.Config.builder().withMaxConnectionPoolSize(1).build());
    }

    @Test
    void warmAdmissionsSkipPolicyReadsEvenAfterAnUnrelatedCommit() {
        var observer = new Reads("pooled");
        var reads = observer.count;
        try (var fixture = new Fixture(observer, Map.of());
                var driver = singleConnection(fixture, fixture.reader("pooled"));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(1, session.run("RETURN 1").single().get(0).asInt());
            assertTrue(reads.getAndSet(0) > 0, "cold login and admission read policy");
            assertEquals(2, session.run("RETURN 2").single().get(0).asInt());
            assertEquals(0, reads.get(), "warm admission");
            fixture.system("CREATE ROLE unrelated");
            assertEquals(3, session.run("RETURN 3").single().get(0).asInt());
            assertEquals(0, reads.get(), "unrelated publication");
        }
    }

    @Test
    void evictionCostsOneColdReadAndDoesNotChangeAccess() {
        var observer = new Reads("pooled");
        try (var fixture = new Fixture(observer, Map.of());
                var driver = singleConnection(fixture, fixture.reader("pooled"));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var system = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database("system");
            // Populate the name index via real home lookups. No additional passwords or sessions are needed.
            try (var tx = system.beginTx()) {
                for (int i = 0; i < 8192; i++) {
                    var user = tx.createNode(org.neo4j.graphdb.Label.label("User"));
                    user.setProperty("name", "idle" + i);
                    user.setProperty("id", java.util.UUID.randomUUID().toString());
                }
                tx.commit();
            }
            var homes = system.getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.database.DefaultDatabaseResolver.class);
            var query = "MATCH (n) RETURN count(n)";
            assertEquals(0, session.run(query).single().get(0).asInt());
            observer.count.set(0);
            for (int i = 0; i < 8192; i++) assertEquals("neo4j", homes.defaultDatabase("idle" + i));
            assertEquals(0, session.run(query).single().get(0).asInt());
            assertEquals(1, observer.count.getAndSet(0));
            assertEquals(0, session.run(query).single().get(0).asInt());
            assertEquals(0, observer.count.get());
            try (var fresh = singleConnection(fixture, "pooled");
                    var next = fresh.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(0, next.run(query).single().get(0).asInt());
                assertEquals(2, observer.count.get(), "a new login checks identity twice but reuses the warm policy");
            }
        }
    }

    @Test
    void lateFillCannotReplaceNewerAuthority() throws Exception {
        raceAdmission(false);
    }

    @Test
    void hitStillChecksPublicationAtRegistration() throws Exception {
        raceAdmission(true);
    }

    private static void raceAdmission(boolean warm) throws Exception {
        var barrier = new AuthorizationOrderingIntegrationTest.Barrier();
        var armed = new AtomicBoolean();
        var observer = new Reads("pooled") {
            @Override
            public void nativeAuthorityLoaded(String name) {
                if (!warm && name.equals("pooled") && armed.compareAndSet(true, false)) barrier.pause();
            }

            @Override
            public void initializing(org.dozerdb.security.AuthorizationLease lease) {
                if (warm && lease.origin().executingUser().equals("pooled") && armed.compareAndSet(true, false))
                    barrier.pause();
            }
        };
        var executor = Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture(observer, Map.of());
                var driver = singleConnection(fixture, fixture.reader("pooled"));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            try (var admin = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                admin.run("CREATE (:Secret)").consume();
            }
            var query = "MATCH (n:Secret) RETURN count(n)";
            assertEquals(1, session.run(query).single().get(0).asInt());
            // Hold one authenticated kernel admission. A driver's retry would obscure its refusal.
            var api = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database("neo4j");
            var login = api.getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.api.security.AuthManager.class)
                    .login(
                            org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken("pooled", PASSWORD),
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
            if (!warm) fixture.system("GRANT ROLE editor TO pooled");
            observer.count.set(0);
            armed.set(true);
            var racing = executor.submit(() -> {
                Class<? extends RuntimeException> refused = warm
                        ? org.neo4j.graphdb.security.AuthorizationViolationException.class
                        : org.neo4j.graphdb.TransientTransactionFailureException.class;
                org.junit.jupiter.api.Assertions.assertThrows(
                        refused,
                        () -> api.beginTransaction(org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, login)
                                .close());
            });
            try {
                barrier.awaitEntry();
                assertEquals(warm ? 0 : 1, observer.count.get());
                fixture.system("DENY TRAVERSE ON GRAPH neo4j NODES Secret TO reader");
                try (var other = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(0, other.run(query).single().get(0).asInt());
                }
                observer.count.set(0);
            } finally {
                barrier.release.countDown();
            }
            racing.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertEquals(0, session.run(query).single().get(0).asInt());
            assertEquals(0, observer.count.get(), "the newer read remains warm");
        } finally {
            barrier.release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, TimeUnit.SECONDS));
        }
    }

    @Test
    void sessionsKeepWorkingAndGetEveryStateWhilePolicyChangesPublish() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.system("CREATE ROLE racer AS COPY OF editor");
            for (int user = 0; user < USERS; user++) {
                fixture.system("CREATE USER racer" + user + " SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
                fixture.system("GRANT ROLE racer TO racer" + user);
            }
            try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("UNWIND range(1, $items) AS i CREATE (:Item {i: i})", Map.of("items", ITEMS))
                        .consume();
                session.run("UNWIND range(1, $secrets) AS i CREATE (:Secret {i: i})", Map.of("secrets", SECRETS))
                        .consume();
                // The editor role writes with existing names only: the label and the property key exist first.
                session.run("CREATE (t:Trace {id: -1}) DELETE t").consume();
            }

            // No observation yet: change 0, the base state, is observed like every other.
            for (int user = 0; user < USERS; user++) {
                settledReads.set(user, -1);
                settledWrites.set(user, -1);
            }
            var pool = Executors.newFixedThreadPool(USERS);
            var workers = new ArrayList<Future<?>>();
            try {
                for (int user = 0; user < USERS; user++) {
                    int number = user;
                    workers.add(pool.submit(() -> {
                        work(fixture, number);
                        return null;
                    }));
                }
                awaitSettled(0);
                for (int change = 1; change <= CHANGES; change++) {
                    started.incrementAndGet();
                    fixture.system(State.change(change));
                    committed.incrementAndGet();
                    awaitSettled(change);
                }
            } finally {
                stop.set(true);
                pool.shutdown();
            }
            for (var worker : workers) worker.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            assertTrue(pool.awaitTermination(WaitLimit.SECONDS, TimeUnit.SECONDS), "workers still running");

            assertTrue(violations.isEmpty(), () -> violations.size() + " violations: " + List.copyOf(violations));
            var stored = new HashSet<Long>();
            try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("MATCH (t:Trace) RETURN t.id AS id")
                        .forEachRemaining(row -> stored.add(row.get("id").asLong()));
            }
            var lost = new HashSet<>(told);
            lost.removeAll(stored);
            assertEquals(Set.of(), lost, "writes acknowledged to the client but not stored");
            var kept = new HashSet<>(refused);
            kept.retainAll(stored);
            assertEquals(Set.of(), kept, "writes refused to the client but stored");
            System.out.println("[measure] authorization concurrency: " + statements.get() + " statements, "
                    + told.size() + " acknowledged writes, " + refused.size() + " refused writes, racing outcomes "
                    + racing);
        }
    }

    /** Waits until every user has read and written in the state of {@code change}, with no change in flight. */
    private void awaitSettled(int change) {
        WaitLimit.until(
                "every user observes change " + change + " settled",
                () -> {
                    if (!violations.isEmpty()) return true;
                    for (int user = 0; user < USERS; user++)
                        if (settledReads.get(user) < change || settledWrites.get(user) < change) return false;
                    return true;
                },
                () -> "settled reads " + settledReads + ", writes " + settledWrites + ", violations " + violations);
        assertTrue(violations.isEmpty(), () -> violations.size() + " violations: " + List.copyOf(violations));
    }

    private void work(Fixture fixture, int user) {
        try (Driver driver =
                GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic("racer" + user, PASSWORD))) {
            long sequence = 0;
            while (!stop.get()) {
                boolean write = sequence % 2 == 1;
                long id = (long) user * 1_000_000 + sequence++;
                int seen = committed.get();
                int before = started.get();
                Neo4jException failure = null;
                String outcome;
                try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    if (write) {
                        session.run("CREATE (:Trace {id: $id})", Map.of("id", id))
                                .consume();
                        outcome = "written";
                    } else {
                        var rows = session.run(READ).list();
                        long secrets = rows.stream()
                                .filter(row -> row.get("secret").asBoolean())
                                .count();
                        outcome = "records " + rows.size() + ", secrets " + secrets;
                    }
                } catch (Neo4jException error) {
                    failure = error;
                    outcome = error.code();
                }
                int after = started.get();
                statements.incrementAndGet();
                if (write) account(id, failure);
                boolean settled = before == seen && after == seen;
                String expected =
                        write ? State.after(seen).write() : State.after(seen).read();
                if (settled) {
                    if (!expected.equals(outcome))
                        violations.add("racer" + user + (write ? " write" : " read") + " after change " + seen
                                + " expected " + expected + " but got " + describe(outcome, failure));
                    else (write ? settledWrites : settledReads).set(user, seen);
                } else if (!allowedWhileRacing(write, seen, after, outcome)) {
                    violations.add("racer" + user + (write ? " write" : " read") + " racing changes " + (seen + 1)
                            + ".." + after + " got " + describe(outcome, failure));
                } else if (failure != null) {
                    racing.computeIfAbsent(failure.code(), code -> new AtomicLong())
                            .incrementAndGet();
                }
            }
        }
    }

    /** What the client was told of a write: stored, not stored, or (only when the server says so) uncertain. */
    private void account(long id, Neo4jException failure) {
        if (failure == null) {
            told.add(id);
            return;
        }
        String message = String.valueOf(failure.getMessage());
        if (message.contains("COMMITTED_BUT_UNACKNOWLEDGED")) told.add(id);
        else if (!message.contains("UNCERTAIN")) refused.add(id);
    }

    /**
     * A statement that raced one or more changes may get the state of any change it overlapped, or a refusal that
     * says its authority ended or that it may be retried.
     */
    private static boolean allowedWhileRacing(boolean write, int seen, int after, String outcome) {
        for (int change = seen; change <= after; change++) {
            var state = State.after(change);
            if (outcome.equals(write ? state.write() : state.read())) return true;
        }
        return outcome.equals("Neo.ClientError.Security.AuthorizationExpired")
                || outcome.equals("Neo.ClientError.Security.Unauthorized")
                || outcome.startsWith("Neo.TransientError.");
    }

    private static String describe(String outcome, Neo4jException failure) {
        return failure == null ? outcome : outcome + " (" + failure.getMessage() + ")";
    }
}
