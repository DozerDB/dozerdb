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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.dozerdb.security.AuthorizationLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;

/** Each policy command commits on an independent administrator connection before the next Bolt transaction. */
class NativePolicyTransitionsIntegrationTest {
    private static final String PASSWORD = "release-password-123";
    private static final SessionConfig GRAPH = SessionConfig.forDatabase("neo4j");
    private static final SessionConfig SYSTEM = SessionConfig.forDatabase("system");

    private static Driver login(Fixture fixture, String name) {
        return GraphDatabase.driver(
                fixture.server.boltURI(),
                AuthTokens.basic(name, PASSWORD),
                Config.builder().withMaxConnectionPoolSize(1).build());
    }

    private static void createWorker(Fixture fixture) {
        fixture.system("CREATE USER worker SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
    }

    private static void visible(Session session, int count) {
        assertEquals(
                count,
                session.run("MATCH (n:Probe) RETURN count(n)").single().get(0).asInt());
    }

    @Test
    void membershipFollowsTheRoleAcrossRenameButNotDropAndNameReuse() {
        try (var f = new Fixture();
                var control = f.admin.session(GRAPH)) {
            control.run("CREATE (:Probe)").consume();
            createWorker(f);
            f.system("CREATE ROLE reports AS COPY OF reader");
            try (var worker = login(f, "worker");
                    var graph = worker.session(GRAPH)) {
                visible(graph, 0);
                f.system("GRANT ROLE reports TO worker");
                visible(graph, 1);
                f.system("REVOKE ROLE reports FROM worker");
                visible(graph, 0);
                f.system("GRANT ROLE reports TO worker");
                visible(graph, 1);
                f.system("RENAME ROLE reports TO archive");
                visible(graph, 1);
                f.system("CREATE ROLE reports AS COPY OF admin");
                assertThrows(
                        Neo4jException.class, () -> graph.run("CREATE (:Probe)").consume());
                f.system("DROP ROLE archive");
                visible(graph, 0);
                f.system("CREATE ROLE archive AS COPY OF reader");
                visible(graph, 0);
                try (var fresh = login(f, "worker");
                        var next = fresh.session(GRAPH)) {
                    visible(next, 0);
                    f.system("GRANT ROLE archive TO worker");
                    visible(graph, 1);
                    visible(next, 1);
                }
                visible(control, 1);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DROP USER worker", "RENAME USER worker TO renamed"})
    void aStaleSessionCannotUseTheNewOwnersRightsEvenWithTheSamePassword(String change) {
        try (var f = new Fixture();
                var control = f.admin.session(GRAPH);
                var worker = login(f, f.reader("worker"));
                var graph = worker.session(GRAPH)) {
            control.run("CREATE (:Probe)").consume();
            visible(graph, 1);
            f.system(change);
            createWorker(f);
            f.system("GRANT ROLE editor TO worker");
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized",
                    assertThrows(
                                    Neo4jException.class,
                                    () -> graph.run("RETURN 1").consume())
                            .code());
            visible(control, 1);
            if (change.startsWith("RENAME")) {
                try (var renamed = login(f, "renamed");
                        var retained = renamed.session(GRAPH)) {
                    visible(retained, 1);
                    f.system("REVOKE ROLE reader FROM renamed");
                    visible(retained, 0);
                    try (var again = login(f, "renamed");
                            var after = again.session(GRAPH)) {
                        visible(after, 0);
                    }
                }
            }
            try (var fresh = login(f, "worker");
                    var next = fresh.session(GRAPH)) {
                next.run("CREATE (:Probe)").consume();
            }
            visible(control, 2);
        }
    }

    @Test
    void requiringThenClearingAPasswordChangeRestrictsWarmAndFreshLogins() {
        try (var f = new Fixture();
                var control = f.admin.session(GRAPH);
                var worker = login(f, f.reader("worker"));
                var graph = worker.session(GRAPH)) {
            control.run("CREATE (:Probe)").consume();
            visible(graph, 1);
            f.system("ALTER USER worker SET PASSWORD CHANGE REQUIRED");
            assertEquals(
                    "Neo.ClientError.Security.Unauthorized",
                    assertThrows(
                                    Neo4jException.class,
                                    () -> graph.run("RETURN 1").consume())
                            .code());
            try (var restricted = login(f, "worker");
                    var next = restricted.session(GRAPH)) {
                assertEquals(
                        "Neo.ClientError.Security.CredentialsExpired",
                        assertThrows(
                                        Neo4jException.class,
                                        () -> next.run("RETURN 1").consume())
                                .code());
                visible(control, 1);
                f.system("ALTER USER worker SET PASSWORD CHANGE NOT REQUIRED");
                assertThrows(Neo4jException.class, () -> next.run("RETURN 1").consume());
                try (var fresh = login(f, "worker");
                        var restored = fresh.session(GRAPH)) {
                    visible(restored, 1);
                }
            }
            visible(control, 1);
        }
    }

    private record Operation(String privilege, SessionConfig database, String statement, boolean filtered) {
        @Override
        public String toString() {
            return privilege;
        }
    }

    static Stream<Operation> operations() {
        return Stream.of(
                new Operation("ACCESS ON HOME DATABASE", GRAPH, "RETURN 1", false),
                new Operation("MATCH {*} ON GRAPH * NODES Probe", GRAPH, "MATCH (n:Probe) RETURN n.value", true),
                new Operation(
                        "MATCH {*} ON HOME GRAPH RELATIONSHIPS LINK", GRAPH, "MATCH ()-[r:LINK]->() RETURN r", true),
                new Operation("WRITE ON GRAPH neo4j", GRAPH, "CREATE (:Probe) RETURN 1", false),
                new Operation("SHOW INDEX ON DATABASE *", GRAPH, "SHOW INDEXES", false),
                new Operation(
                        "CREATE NEW NODE LABEL ON DATABASE neo4j", GRAPH, "CREATE (:UniqueLabel) RETURN 1", false),
                new Operation("CREATE DATABASE ON DBMS", SYSTEM, "CREATE DATABASE neo4j IF NOT EXISTS", false),
                new Operation("SHOW USER ON DBMS", SYSTEM, "SHOW USERS", false),
                new Operation("SHOW ROLE ON DBMS", SYSTEM, "SHOW ROLES", false),
                new Operation("SHOW PRIVILEGE ON DBMS", SYSTEM, "SHOW PRIVILEGES", false),
                new Operation(
                        "SHOW SETTING db.logs.query.* ON DBMS", SYSTEM, "SHOW SETTINGS 'db.logs.query.enabled'", true),
                new Operation(
                        "SHOW TRANSACTION (neo4j) ON DATABASE neo4j",
                        SYSTEM,
                        "SHOW TRANSACTIONS YIELD username WHERE username = 'neo4j' RETURN username",
                        true),
                new Operation("EXECUTE PROCEDURE db.labels ON DBMS", GRAPH, "CALL db.labels()", false),
                new Operation("EXECUTE FUNCTION release.hold ON DBMS", GRAPH, "RETURN release.hold(17)", false),
                new Operation("LOAD ON ALL DATA", GRAPH, "LOAD CSV FROM 'file:///rows.csv' AS row RETURN row", false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("operations")
    void nextTransactionSeesEveryGrantDenyAndRevoke(Operation op, @TempDir Path imports) throws Exception {
        Files.writeString(imports.resolve("rows.csv"), "1\n");
        try (var f = new Fixture(
                        AuthorizationLifecycle.NONE, Map.of(GraphDatabaseSettings.load_csv_file_url_root, imports));
                var control = f.admin.session(GRAPH)) {
            control.run("CREATE (:Probe {value: 1})-[:LINK]->(:Probe)").consume();
            createWorker(f);
            f.system("CREATE ROLE allowance");
            f.system("CREATE ROLE refusal");
            f.system("GRANT ROLES allowance, refusal TO worker");
            // Remove only the overlapping default, so the tested grant is necessary.
            String privilege = op.privilege();
            if (privilege.startsWith("EXECUTE PROCEDURE")) f.system("REVOKE EXECUTE PROCEDURE * ON DBMS FROM PUBLIC");
            if (privilege.startsWith("EXECUTE FUNCTION")) f.system("REVOKE EXECUTE FUNCTION * ON DBMS FROM PUBLIC");
            if (privilege.startsWith("ACCESS") || privilege.startsWith("LOAD"))
                f.system("REVOKE " + privilege + " FROM PUBLIC");
            if (privilege.contains("RELATIONSHIPS") || privilege.startsWith("EXECUTE PROCEDURE"))
                f.system("GRANT TRAVERSE ON GRAPH * NODES * TO allowance");
            if (privilege.startsWith("CREATE NEW")) f.system("GRANT WRITE ON GRAPH neo4j TO allowance");
            try (var worker = login(f, "worker");
                    var session = worker.session(op.database());
                    var target = control.beginTransaction()) {
                target.run("RETURN 1").consume();
                var checks = new Checks(f, op, session, target);
                checks.expect(false);
                checks.change("GRANT " + privilege + " TO allowance", true);
                checks.change("DENY " + privilege + " TO refusal", false);
                checks.change("REVOKE DENY " + privilege + " FROM refusal", true);
                checks.change("REVOKE GRANT " + privilege + " FROM allowance", false);
                checks.change("GRANT " + privilege + " TO allowance", true);
                checks.change("DENY " + privilege + " TO allowance", false);
                checks.change("REVOKE " + privilege + " FROM allowance", false);
                // A new grant must no longer be masked by the removed deny.
                checks.change("GRANT " + privilege + " TO allowance", true);
                target.commit();
            }
        }
    }

    private static final class Checks {
        private final Fixture fixture;
        private final Operation operation;
        private final Session existing;
        private final Transaction control;
        private int label;

        Checks(Fixture fixture, Operation operation, Session existing, Transaction control) {
            this.fixture = fixture;
            this.operation = operation;
            this.existing = existing;
            this.control = control;
        }

        void change(String command, boolean allowed) {
            fixture.system(command);
            expect(allowed);
        }

        void expect(boolean allowed) {
            check(existing, allowed);
            try (var worker = login(fixture, "worker");
                    var fresh = worker.session(operation.database())) {
                check(fresh, allowed);
            }
            assertEquals(1, control.run("RETURN 1").single().get(0).asInt());
        }

        private void check(Session session, boolean allowed) {
            // Token creation must ask for a name that no earlier successful operation created.
            String query = operation.statement().replace("UniqueLabel", "UniqueLabel" + ++label);
            if (allowed && query.startsWith("CREATE DATABASE")) {
                session.run(query).consume();
            } else if (allowed || operation.filtered()) {
                assertEquals(allowed, !session.run(query).list().isEmpty(), query);
            } else {
                var denial = assertThrows(
                        Neo4jException.class, () -> session.run(query).consume(), query);
                assertEquals("Neo.ClientError.Security.Forbidden", denial.code(), denial::getMessage);
            }
        }
    }

    @Test
    void publicChangesReachWarmSessionsEvenWithoutExplicitMembership() {
        try (var f = new Fixture();
                var control = f.admin.session(GRAPH)) {
            control.run("CREATE (:Probe)").consume();
            createWorker(f);
            try (var worker = login(f, "worker");
                    var graph = worker.session(GRAPH);
                    var reader = login(f, f.reader("readeruser"));
                    var other = reader.session(GRAPH)) {
                visible(graph, 0);
                visible(other, 1);
                f.system("GRANT MATCH {*} ON GRAPH neo4j TO PUBLIC");
                visible(graph, 1);
                visible(other, 1);
                f.system("DENY MATCH {*} ON GRAPH neo4j TO PUBLIC");
                visible(other, 0);
                visible(graph, 0);
                try (var fresh = login(f, "readeruser");
                        var next = fresh.session(GRAPH)) {
                    visible(next, 0);
                }
                f.system("REVOKE DENY MATCH {*} ON GRAPH neo4j FROM PUBLIC");
                visible(graph, 1);
                visible(other, 1);
                f.system("REVOKE GRANT MATCH {*} ON GRAPH neo4j FROM PUBLIC");
                visible(graph, 0);
                visible(other, 1);
                visible(control, 1);
            }
        }
    }
}
