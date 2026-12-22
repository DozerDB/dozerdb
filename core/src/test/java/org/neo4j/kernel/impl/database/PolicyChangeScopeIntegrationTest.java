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

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Gate;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Hold;

/**
 * Which open work a committed policy change ends, observed through authenticated Bolt clients: the work of the
 * users whose authority the change can reduce, and nobody else's.
 */
class PolicyChangeScopeIntegrationTest {
    private static final String PASSWORD = "release-password-123";
    private static final AtomicInteger NUMBER = new AtomicInteger();
    private static Fixture fixture;

    @BeforeAll
    static void start() {
        fixture = new Fixture();
        try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("CREATE (:Survivor {scenario: 'tokens'})").consume();
        }
    }

    @AfterAll
    static void stop() {
        if (fixture != null) fixture.close();
    }

    @AfterEach
    void disarm() {
        Hold.gate.set(null);
    }

    /** The names of one scenario: the user whose work is observed, the role it holds, and another user and role. */
    record Names(String subject, String held, String other, String otherRole) {}

    /** A policy change made while the subject's stream is held. */
    interface Change {
        void apply(Names names);
    }

    record Scenario(String name, List<String> setup, Change change) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static String fill(String statement, Names names) {
        return statement
                .replace("<subject>", names.subject())
                .replace("<held>", names.held())
                .replace("<otherRole>", names.otherRole())
                .replace("<other>", names.other());
    }

    private static Scenario administrator(String name, List<String> setup, String statement) {
        return new Scenario(name, setup, names -> fixture.system(fill(statement, names)));
    }

    private static Scenario administrator(String name, String statement) {
        return administrator(name, List.of(), statement);
    }

    /** The user changes its own password on a connection of its own. */
    private static void ownPasswordChange(String user) {
        try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic(user, PASSWORD));
                var session = driver.session(SessionConfig.forDatabase("system"))) {
            session.run(
                            "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                            Map.of("old", PASSWORD, "new", PASSWORD + "-renewed"))
                    .consume();
        }
    }

    static Stream<Scenario> changesThatConcernSomeoneElse() {
        return Stream.of(
                new Scenario(
                        "another user's own password change", List.of(), names -> ownPasswordChange(names.other())),
                administrator(
                        "another user's password reset",
                        "ALTER USER <other> SET PASSWORD 'reset-password-123' CHANGE NOT REQUIRED"),
                administrator(
                        "a new user", "CREATE USER <other>new SET PASSWORD 'fresh-password-123' CHANGE NOT REQUIRED"),
                administrator("another user dropped", "DROP USER <other>"),
                administrator("another user suspended", "ALTER USER <other> SET STATUS SUSPENDED"),
                administrator("another user renamed", "RENAME USER <other> TO <other>renamed"),
                administrator("another user's home database", "ALTER USER <other> SET HOME DATABASE neo4j"),
                administrator("the held role granted to another user", "GRANT ROLE <held> TO <other>"),
                administrator(
                        "the held role revoked from another user",
                        List.of("GRANT ROLE <held> TO <other>"),
                        "REVOKE ROLE <held> FROM <other>"),
                administrator("a new role", "CREATE ROLE <held>new"),
                administrator("a copy of the held role", "CREATE ROLE <held>copy AS COPY OF <held>"),
                administrator("another role dropped", "DROP ROLE <otherRole>"),
                administrator("another role renamed", "RENAME ROLE <otherRole> TO <otherRole>renamed"),
                administrator("a privilege granted to another role", "GRANT WRITE ON GRAPH neo4j TO <otherRole>"),
                administrator("a privilege denied to another role", "DENY MATCH {*} ON GRAPH neo4j TO <otherRole>"),
                administrator(
                        "a privilege revoked from another role",
                        List.of("GRANT WRITE ON GRAPH neo4j TO <otherRole>"),
                        "REVOKE WRITE ON GRAPH neo4j FROM <otherRole>"));
    }

    static Stream<Scenario> changesThatConcernTheSubject() {
        return Stream.of(
                administrator("its role revoked", "REVOKE ROLE <held> FROM <subject>"),
                administrator("another role granted to it", "GRANT ROLE <otherRole> TO <subject>"),
                administrator("a privilege granted to its role", "GRANT CREATE USER ON DBMS TO <held>"),
                administrator(
                        "a privilege denied to its role", "DENY READ {secret} ON GRAPH neo4j NODES Hidden TO <held>"),
                administrator(
                        "a privilege revoked from its role",
                        List.of("GRANT CREATE USER ON DBMS TO <held>"),
                        "REVOKE CREATE USER ON DBMS FROM <held>"),
                administrator(
                        "a privilege denied to PUBLIC", "DENY READ {<held>} ON GRAPH neo4j NODES Hidden TO PUBLIC"),
                administrator("its role renamed", "RENAME ROLE <held> TO <held>renamed"),
                administrator("its role dropped", "DROP ROLE <held>"),
                administrator("its suspension", "ALTER USER <subject> SET STATUS SUSPENDED"),
                administrator(
                        "its password reset",
                        "ALTER USER <subject> SET PASSWORD 'reset-password-123' CHANGE NOT REQUIRED"),
                administrator("its renaming", "RENAME USER <subject> TO <subject>renamed"),
                administrator("its home database", "ALTER USER <subject> SET HOME DATABASE neo4j"),
                administrator("its removal", "DROP USER <subject>"),
                new Scenario(
                        "its own password change on another connection",
                        List.of(),
                        names -> ownPasswordChange(names.subject())));
    }

    private static Names prepare(Scenario scenario) {
        int number = NUMBER.incrementAndGet();
        var names = new Names("subject" + number, "held" + number, "other" + number, "otherrole" + number);
        fixture.system("CREATE ROLE " + names.held() + " AS COPY OF publisher");
        fixture.system("CREATE ROLE " + names.otherRole() + " AS COPY OF reader");
        for (var user : List.of(names.subject(), names.other()))
            fixture.system("CREATE USER " + user + " SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
        fixture.system("GRANT ROLE " + names.held() + " TO " + names.subject());
        fixture.system("GRANT ROLE " + names.otherRole() + " TO " + names.other());
        for (var statement : scenario.setup()) fixture.system(fill(statement, names));
        return names;
    }

    /**
     * The subject writes in an explicit transaction, streams until the third row is held, the change commits, and
     * the subject then reads the rest and commits.
     */
    private static ResultReleaseIntegrationTest.Outcome whileStreaming(Names names, Scenario scenario)
            throws Exception {
        try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic(names.subject(), PASSWORD))) {
            var gate = new Gate(1003);
            Hold.gate.set(gate);
            return ResultReleaseIntegrationTest.whileHeld(
                    gate, () -> scenario.change().apply(names), received -> {
                        try (var session = driver.session(SessionConfig.builder()
                                        .withDatabase("neo4j")
                                        .withFetchSize(10)
                                        .build());
                                var transaction = session.beginTransaction()) {
                            transaction
                                    .run(
                                            "CREATE (:Survivor {scenario: $scenario})",
                                            Map.of("scenario", names.subject()))
                                    .consume();
                            var result = transaction.run(ResultReleaseIntegrationTest.STREAM);
                            while (result.hasNext())
                                received.add(result.next().get("x").asLong());
                            transaction
                                    .run("MATCH (n:Survivor) RETURN count(n) AS n")
                                    .single();
                            transaction.commit();
                        }
                    });
        }
    }

    private static long written(Names names) {
        try (var session = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
            return session.run(
                            "MATCH (n:Survivor {scenario: $scenario}) RETURN count(n) AS n",
                            Map.of("scenario", names.subject()))
                    .single()
                    .get("n")
                    .asLong();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changesThatConcernSomeoneElse")
    void aChangeThatConcernsSomeoneElseLeavesAnOpenTransactionAndItsStreamRunning(Scenario scenario) throws Exception {
        var names = prepare(scenario);
        var outcome = whileStreaming(names, scenario);
        assertNull(outcome.failure(), () -> String.valueOf(outcome.failure()));
        assertEquals(List.of(1001L, 1002L, 1003L, 1004L, 1005L, 1006L), outcome.received());
        assertEquals(1, written(names), "The transaction open during the change must commit");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changesThatConcernTheSubject")
    void aChangeToAUsersOwnAuthorityEndsItsOpenTransactionAndStream(Scenario scenario) throws Exception {
        var names = prepare(scenario);
        var outcome = whileStreaming(names, scenario);
        ResultReleaseIntegrationTest.assertRefusedAfter(outcome, List.of(1001L, 1002L));
        assertEquals("Neo.ClientError.Security.Unauthorized", outcome.failure().code());
        assertEquals(0, written(names), "Nothing the ended transaction wrote is kept");
    }

    private static String code(org.junit.jupiter.api.function.Executable work) {
        return assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, work)
                .code();
    }

    /**
     * A password is often changed because it leaked: the change ends the user's open work on every connection,
     * and connections that logged in with the old password, the changing one included, must log in again.
     */
    @org.junit.jupiter.api.Test
    void aUsersOwnPasswordChangeEndsItsOtherSessionsAndItsConnectionsMustLogInAgain() {
        var names = prepare(new Scenario("own password", List.of(), ignored -> {}));
        var old = AuthTokens.basic(names.subject(), PASSWORD);
        try (var elsewhere = GraphDatabase.driver(fixture.server.boltURI(), old);
                var changing = GraphDatabase.driver(fixture.server.boltURI(), old);
                var open = elsewhere.session(SessionConfig.forDatabase("neo4j"));
                var system = changing.session(SessionConfig.forDatabase("system"))) {
            var transaction = open.beginTransaction();
            transaction
                    .run("CREATE (:Survivor {scenario: $scenario})", Map.of("scenario", names.subject()))
                    .consume();
            system.run(
                            "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                            Map.of("old", PASSWORD, "new", PASSWORD + "-renewed"))
                    .consume();
            assertEquals(
                    "Neo.ClientError.Security.AuthorizationExpired",
                    code(() -> transaction.run("RETURN 1").consume()));
            assertEquals(0, written(names));
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized",
                    code(() -> system.run("SHOW CURRENT USER").consume()));
        }
        try (var stale = GraphDatabase.driver(fixture.server.boltURI(), old);
                var session = stale.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized",
                    code(() -> session.run("RETURN 1").consume()));
        }
        try (var renewed = GraphDatabase.driver(
                        fixture.server.boltURI(), AuthTokens.basic(names.subject(), PASSWORD + "-renewed"));
                var session = renewed.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(1, session.run("RETURN 1 AS one").single().get("one").asInt());
        }
    }
}
