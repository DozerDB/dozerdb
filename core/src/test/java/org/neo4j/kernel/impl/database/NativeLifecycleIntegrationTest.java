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

import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;

class NativeLifecycleIntegrationTest {
    private static final String PASSWORD = "lifecycle-password-123";

    private static void bootstrap(org.neo4j.harness.Neo4j server) {
        try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            system.run(
                            "ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password",
                            java.util.Map.of("password", PASSWORD))
                    .consume();
        }
    }

    private static void admitted(org.neo4j.harness.Neo4j server, String user, String password, String database) {
        try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(user, password));
                var session = driver.session(SessionConfig.forDatabase(database))) {
            assertEquals(
                    1, session.run("RETURN 1 AS value").single().get("value").asInt());
        }
    }

    @Test
    void suspensionAndHomeStateAgreeWithInspectionAndNewAdmission() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                system.run(
                                "CREATE USER dormant SET PASSWORD $password CHANGE NOT REQUIRED SET STATUS SUSPENDED SET HOME DATABASE other",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                var row = system.run(
                                "SHOW USERS YIELD user, roles, suspended, home, passwordChangeRequired WHERE user = 'dormant' RETURN *")
                        .single();
                assertTrue(row.get("suspended").asBoolean());
                assertEquals("other", row.get("home").asString());
                assertEquals(java.util.List.of("PUBLIC"), row.get("roles").asList(org.neo4j.driver.Value::asString));
                assertFalse(row.get("passwordChangeRequired").asBoolean());
                assertThrows(Neo4jException.class, () -> admitted(server, "dormant", PASSWORD, "other"));
                system.run("ALTER USER dormant SET STATUS ACTIVE").consume();
                admitted(server, "dormant", PASSWORD, "other");
                assertThrows(Neo4jException.class, () -> admitted(server, "dormant", PASSWORD, "neo4j"));
                system.run("ALTER USER dormant SET HOME DATABASE neo4j").consume();
                admitted(server, "dormant", PASSWORD, "neo4j");
                assertThrows(Neo4jException.class, () -> admitted(server, "dormant", PASSWORD, "other"));
                system.run("ALTER USER dormant REMOVE HOME DATABASE").consume();
                assertTrue(system.run("SHOW USERS YIELD user, home WHERE user = 'dormant' RETURN home")
                        .single()
                        .get("home")
                        .isNull());
            }
        }
    }

    @Test
    void reusedConnectionsObserveSuspensionReactivationAndHomeChangesAtNewTransactions() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                system.run(
                                "CREATE USER connected SET PASSWORD $password CHANGE NOT REQUIRED SET HOME DATABASE neo4j",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                try (var user = GraphDatabase.driver(
                                server.boltURI(),
                                AuthTokens.basic("connected", PASSWORD),
                                org.neo4j.driver.Config.builder()
                                        .withMaxConnectionPoolSize(1)
                                        .build());
                        var graph = user.session(SessionConfig.forDatabase("neo4j"));
                        var other = user.session(SessionConfig.forDatabase("other"))) {
                    var connection = connectionAtNewTransaction(graph, system);
                    system.run("ALTER USER connected SET HOME DATABASE other").consume();
                    assertThrows(Neo4jException.class, graph::beginTransaction);
                    assertEquals(connection, connectionAtNewTransaction(other, system));
                    system.run("ALTER USER connected SET STATUS SUSPENDED").consume();
                    assertThrows(Neo4jException.class, other::beginTransaction);
                    system.run("ALTER USER connected SET STATUS ACTIVE").consume();
                    assertEquals(connection, connectionAtNewTransaction(other, system));
                    system.run("ALTER USER connected REMOVE HOME DATABASE").consume();
                    assertThrows(Neo4jException.class, other::beginTransaction);
                    assertEquals(connection, connectionAtNewTransaction(graph, system));
                }
            }
        }
    }

    private static String connectionAtNewTransaction(org.neo4j.driver.Session graph, org.neo4j.driver.Session system) {
        try (var transaction = graph.beginTransaction()) {
            assertEquals(
                    1,
                    transaction.run("RETURN 1 AS value").single().get("value").asInt());
            var connection = system.run(
                            "SHOW TRANSACTIONS YIELD username, connectionId WHERE username = 'connected' RETURN connectionId")
                    .single()
                    .get("connectionId")
                    .asString();
            assertFalse(connection.isBlank());
            transaction.commit();
            return connection;
        }
    }

    @Test
    void aReusedConnectionCannotBecomeAnotherIdentityAfterRenameAndNameReuse() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER original SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                system.run("GRANT ROLE reader TO original").consume();
                try (var original = GraphDatabase.driver(
                                server.boltURI(),
                                AuthTokens.basic("original", PASSWORD),
                                org.neo4j.driver.Config.builder()
                                        .withMaxConnectionPoolSize(1)
                                        .build());
                        var graph = original.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("RETURN 1").consume();
                    system.run("RENAME USER original TO renamed").consume();
                    system.run("CREATE USER original SET PASSWORD 'different-password-123' CHANGE NOT REQUIRED")
                            .consume();
                    system.run("GRANT ROLE admin TO original").consume();
                    assertThrows(
                            Neo4jException.class,
                            () -> graph.run("CREATE (:StaleIdentity)").consume());
                    admitted(server, "renamed", PASSWORD, "neo4j");
                    assertThrows(Neo4jException.class, () -> admitted(server, "original", PASSWORD, "neo4j"));
                }
            }
        }
    }

    @Test
    void currentUserInspectionAndDefaultRoutingUseTheStoredHome() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                system.run(
                                "CREATE USER homed SET PASSWORD $password CHANGE NOT REQUIRED SET HOME DATABASE other",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                try (var user = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("homed", PASSWORD));
                        var self = user.session(SessionConfig.forDatabase("system"));
                        var home = user.session()) {
                    for (var language : java.util.List.of("5", "25")) {
                        var row = self.run("CYPHER " + language
                                        + " SHOW CURRENT USER YIELD * WHERE user = 'homed' RETURN *")
                                .single();
                        assertEquals("other", row.get("home").asString());
                        assertFalse(row.get("suspended").asBoolean());
                        assertFalse(row.get("passwordChangeRequired").asBoolean());
                        assertEquals(
                                java.util.List.of("PUBLIC"), row.get("roles").asList(org.neo4j.driver.Value::asString));
                        assertThrows(
                                Neo4jException.class,
                                () -> self.run("CYPHER " + language + " SHOW USERS")
                                        .consume());
                    }
                    assertEquals(
                            "other", home.run("RETURN 1").consume().database().name());
                }
            }
        }
    }

    @Test
    void passwordResetInvalidatesExistingConnectionsAndRequiresTheNewPassword() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER resetme SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                try (var old = GraphDatabase.driver(
                                server.boltURI(),
                                AuthTokens.basic("resetme", PASSWORD),
                                org.neo4j.driver.Config.builder()
                                        .withMaxConnectionPoolSize(1)
                                        .build());
                        var graph = old.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("RETURN 1").consume();
                    system.run("ALTER USER resetme SET PASSWORD 'replacement-password-123' CHANGE REQUIRED")
                            .consume();
                    assertThrows(
                            Neo4jException.class, () -> graph.run("RETURN 1").consume());
                    assertThrows(Neo4jException.class, () -> admitted(server, "resetme", PASSWORD, "neo4j"));
                    assertThrows(
                            Neo4jException.class,
                            () -> admitted(server, "resetme", "replacement-password-123", "neo4j"));
                }
                try (var changed = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("resetme", "replacement-password-123"));
                        var self = changed.session(SessionConfig.forDatabase("system"))) {
                    self.run("ALTER CURRENT USER SET PASSWORD FROM 'replacement-password-123' TO 'final-password-123'")
                            .consume();
                }
                admitted(server, "resetme", "final-password-123", "neo4j");
                assertFalse(system.run(
                                "SHOW USERS YIELD user, passwordChangeRequired WHERE user = 'resetme' RETURN passwordChangeRequired")
                        .single()
                        .get(0)
                        .asBoolean());
            }
        }
    }

    /** The stable identifiers a committed policy change of the security log names. */
    private static java.util.List<?> targets(java.util.Map<String, Object> event) {
        return (java.util.List<?>) event.get("targets");
    }

    @Test
    void removalAndDeletionPublishEvidenceForTheOriginalStablePrincipal(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER disposable SET PASSWORD $password CHANGE NOT REQUIRED SET HOME DATABASE neo4j",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                var principal = targets(log.policyEvents().getLast());
                assertEquals(1, principal.size());
                system.run("GRANT ROLE reader TO disposable").consume();
                var before = log.policyEvents();
                var membership = targets(before.getLast());
                assertEquals(2, membership.size());
                assertTrue(membership.contains(principal.getFirst()));
                system.run("ALTER USER disposable REMOVE HOME DATABASE").consume();
                var removed = log.policyEvents();
                assertEquals(before.size() + 1, removed.size());
                assertEquals(principal, targets(removed.getLast()));
                system.run("DROP USER disposable").consume();
                var deleted = log.policyEvents();
                assertEquals(removed.size() + 1, deleted.size());
                assertEquals(membership, targets(deleted.getLast()));
                assertTrue(((String) deleted.getLast().get("action")).contains("REVOKE_ROLE"));
                assertTrue(((String) deleted.getLast().get("action")).contains("DROP_USER"));
                assertEquals("neo4j", deleted.getLast().get("actor"));
                assertEquals("COMMITTED", deleted.getLast().get("outcome"));
                assertThrows(Neo4jException.class, () -> admitted(server, "disposable", PASSWORD, "neo4j"));
                assertFalse(deleted.toString().contains(PASSWORD));
            }
        }
    }

    @Test
    void failedReplacementLeavesUsersCredentialsAndRolesUnchanged(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER retained SET PASSWORD $password CHANGE NOT REQUIRED SET HOME DATABASE neo4j",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                system.run("GRANT ROLE reader TO retained").consume();
                var users =
                        system.run("SHOW USERS YIELD * RETURN * ORDER BY user").list();
                var events = log.policyEvents();
                for (var command : java.util.List.of(
                        "CREATE OR REPLACE USER retained SET PASSWORD 'short'",
                        "RENAME USER retained TO neo4j",
                        "ALTER USER retained SET PASSWORD 'short' SET STATUS SUSPENDED",
                        "ALTER USER neo4j SET STATUS SUSPENDED",
                        "DROP USER neo4j")) {
                    assertThrows(Neo4jException.class, () -> system.run(command).consume(), command);
                    assertEquals(
                            users,
                            system.run("SHOW USERS YIELD * RETURN * ORDER BY user")
                                    .list());
                    assertEquals(events, log.policyEvents());
                }
                for (var command : java.util.List.of(
                        "CREATE USER retained IF NOT EXISTS SET PASSWORD 'unchanged-password-123'",
                        "ALTER USER missing IF EXISTS SET STATUS SUSPENDED",
                        "RENAME USER missing IF EXISTS TO unused",
                        "DROP USER missing IF EXISTS")) {
                    system.run(command).consume();
                    assertEquals(
                            users,
                            system.run("SHOW USERS YIELD * RETURN * ORDER BY user")
                                    .list());
                    assertEquals(events, log.policyEvents());
                }
                admitted(server, "retained", PASSWORD, "neo4j");
            }
        }
    }

    @Test
    void replacementCreatesNewIdentityWithoutOldRolesAndRestartRetainsLifecycleState(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path data,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs)
            throws Exception {
        var log = SecurityLogFile.in(logs);
        java.util.List<org.neo4j.driver.Record> users;
        java.util.List<java.util.Map<String, Object>> events;
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                system.run(
                                "CREATE USER durable SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                var originalId = targets(log.policyEvents().getLast()).getFirst();
                system.run("GRANT ROLE admin TO durable").consume();
                var membership = targets(log.policyEvents().getLast());
                assertEquals(2, membership.size());
                assertTrue(membership.contains(originalId));
                try (var old = GraphDatabase.driver(
                                server.boltURI(),
                                AuthTokens.basic("durable", PASSWORD),
                                org.neo4j.driver.Config.builder()
                                        .withMaxConnectionPoolSize(1)
                                        .build());
                        var graph = old.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("RETURN 1").consume();
                    system.run(
                                    "CREATE OR REPLACE USER durable SET PASSWORD 'replacement-password-123' CHANGE NOT REQUIRED SET HOME DATABASE other")
                            .consume();
                    assertThrows(
                            Neo4jException.class,
                            () -> graph.run("CREATE (:OldIdentity)").consume());
                }
                var replacement = targets(log.policyEvents().getLast());
                assertEquals(3, replacement.size());
                assertTrue(replacement.containsAll(membership));
                assertTrue(((String) log.policyEvents().getLast().get("action")).contains("REVOKE_ROLE"));
                assertEquals(
                        java.util.List.of("PUBLIC"),
                        system.run("SHOW USERS YIELD user, roles WHERE user = 'durable' RETURN roles")
                                .single()
                                .get(0)
                                .asList());
                system.run(
                                "CREATE USER dormant SET AUTH 'native' { SET PASSWORD $password SET PASSWORD CHANGE REQUIRED } SET STATUS SUSPENDED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                system.run(
                                "CREATE USER deleted SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                system.run("DROP USER deleted").consume();
                system.run("RENAME USER durable TO renamed").consume();
                users = system.run("SHOW USERS YIELD * RETURN * ORDER BY user").list();
                events = log.policyEvents();
            }
        }
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    users,
                    system.run("SHOW USERS YIELD * RETURN * ORDER BY user").list());
            // A restart writes no policy event: the log still holds each committed change once.
            assertEquals(events, log.policyEvents());
            admitted(server, "renamed", "replacement-password-123", "other");
            assertThrows(Neo4jException.class, () -> admitted(server, "renamed", "replacement-password-123", "neo4j"));
            for (var rejected : java.util.List.of("dormant", "deleted", "durable"))
                assertThrows(Neo4jException.class, () -> admitted(server, rejected, PASSWORD, "neo4j"));
            system.run("ALTER USER dormant SET STATUS ACTIVE").consume();
            assertThrows(Neo4jException.class, () -> admitted(server, "dormant", PASSWORD, "neo4j"));
            try (var user = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("dormant", PASSWORD));
                    var self = user.session(SessionConfig.forDatabase("system"))) {
                self.run(
                                "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                                java.util.Map.of("old", PASSWORD, "new", "awake-password-123"))
                        .consume();
            }
            admitted(server, "dormant", "awake-password-123", "neo4j");
        }
    }

    @Test
    void wrongPasswordsRemainThrottledAndReaderCannotAdministerNativeUsers(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .withConfig(GraphDatabaseSettings.auth_max_failed_attempts, 2)
                .withConfig(GraphDatabaseSettings.auth_lock_time, java.time.Duration.ofMinutes(5))
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER reader SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                system.run("GRANT ROLE reader TO reader").consume();
                system.run(
                                "CREATE USER throttled SET PASSWORD $password CHANGE NOT REQUIRED",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                try (var reader = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("reader", PASSWORD));
                        var other = reader.session(SessionConfig.forDatabase("system"))) {
                    var users = system.run("SHOW USERS YIELD * RETURN * ORDER BY user")
                            .list();
                    var events = log.policyEvents();
                    for (var command : java.util.List.of(
                            "CREATE OR REPLACE USER throttled SET PASSWORD 'attack-password-123'",
                            "RENAME USER throttled TO stolen",
                            "DROP USER throttled",
                            "ALTER USER throttled SET STATUS SUSPENDED",
                            "ALTER USER reader SET PASSWORD 'attack-password-123'",
                            "ALTER USER reader SET HOME DATABASE system",
                            "SHOW USERS WITH AUTH",
                            "CYPHER 25 SHOW USERS AS COMMANDS"))
                        assertThrows(
                                Neo4jException.class, () -> other.run(command).consume(), command);
                    assertThrows(
                            Neo4jException.class,
                            () -> other.run(
                                            "ALTER CURRENT USER SET PASSWORD FROM 'incorrect-password-123' TO 'attack-password-123'")
                                    .consume());
                    assertEquals(
                            users,
                            system.run("SHOW USERS YIELD * RETURN * ORDER BY user")
                                    .list());
                    assertEquals(events, log.policyEvents());
                }
                for (int attempt = 0; attempt < 2; attempt++)
                    assertThrows(
                            Neo4jException.class, () -> admitted(server, "throttled", "wrong-password-123", "neo4j"));
                var locked = assertThrows(Neo4jException.class, () -> admitted(server, "throttled", PASSWORD, "neo4j"));
                assertEquals("Neo.ClientError.Security.AuthenticationRateLimit", locked.code());
                admitted(server, "reader", PASSWORD, "neo4j");
            }
        }
    }

    @Test
    void granularNativePermissionsPrecedeReplacementAndMixedAlterationEffects(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                for (var user : java.util.List.of("operator", "target"))
                    system.run(
                                    "CREATE USER " + user + " SET PASSWORD $password CHANGE NOT REQUIRED",
                                    java.util.Map.of("password", PASSWORD))
                            .consume();
                system.run("CREATE ROLE lifecycle").consume();
                system.run("GRANT ROLE lifecycle TO operator").consume();
                system.run("GRANT CREATE USER ON DBMS TO lifecycle").consume();
                try (var operator = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("operator", PASSWORD));
                        var delegated = operator.session(SessionConfig.forDatabase("system"))) {
                    delegated
                            .run("CREATE USER created SET PASSWORD 'created-password-123' CHANGE NOT REQUIRED")
                            .consume();
                    var before = log.policyEvents();
                    for (var query : java.util.List.of(
                            "CREATE OR REPLACE USER target SET PASSWORD 'replacement-password-123' CHANGE NOT REQUIRED",
                            "CREATE OR REPLACE USER absent SET PASSWORD 'replacement-password-123' CHANGE NOT REQUIRED",
                            "DROP USER target",
                            "SHOW USERS",
                            "ALTER USER target SET STATUS SUSPENDED"))
                        assertThrows(
                                Neo4jException.class, () -> delegated.run(query).consume(), query);
                    assertEquals(before, log.policyEvents());
                    admitted(server, "target", PASSWORD, "neo4j");
                    system.run("GRANT DROP USER ON DBMS TO lifecycle").consume();
                    delegated
                            .run(
                                    "CREATE OR REPLACE USER target SET PASSWORD 'replacement-password-123' CHANGE NOT REQUIRED")
                            .consume();
                    system.run("GRANT SHOW USER ON DBMS TO lifecycle").consume();
                    assertEquals(4, delegated.run("SHOW USERS").list().size());
                    assertThrows(
                            Neo4jException.class,
                            () -> delegated
                                    .run("CYPHER 25 SHOW USERS AS COMMANDS")
                                    .consume());
                    var auth = delegated
                            .run("SHOW USERS WITH AUTH YIELD user, auth WHERE user = 'target' RETURN auth")
                            .single()
                            .get(0);
                    assertEquals("***", auth.get("password").asString());
                    assertTrue(delegated
                            .run("CYPHER 25 SHOW USERS YIELD user, tags WHERE user = 'target' RETURN tags")
                            .single()
                            .get(0)
                            .isNull());
                    system.run("CYPHER 25 GRANT SHOW USER CREDENTIALS ON DBMS TO lifecycle")
                            .consume();
                    assertEquals(
                            4,
                            delegated
                                    .run("CYPHER 25 SHOW USERS AS COMMANDS")
                                    .list()
                                    .size());
                    system.run("GRANT SET PASSWORDS ON DBMS TO lifecycle").consume();
                    before = log.policyEvents();
                    assertThrows(
                            Neo4jException.class,
                            () -> delegated
                                    .run(
                                            "ALTER USER target SET PASSWORD 'mixed-password-123' CHANGE NOT REQUIRED SET STATUS SUSPENDED")
                                    .consume());
                    assertEquals(before, log.policyEvents());
                    admitted(server, "target", "replacement-password-123", "neo4j");
                    delegated
                            .run("ALTER USER target SET PASSWORD 'updated-password-123' CHANGE NOT REQUIRED")
                            .consume();
                    system.run("GRANT SET USER STATUS ON DBMS TO lifecycle").consume();
                    delegated.run("ALTER USER target SET STATUS SUSPENDED").consume();
                    assertThrows(
                            Neo4jException.class, () -> admitted(server, "target", "updated-password-123", "neo4j"));
                    system.run("DENY SET USER STATUS ON DBMS TO lifecycle").consume();
                    before = log.policyEvents();
                    assertThrows(
                            Neo4jException.class,
                            () -> delegated
                                    .run(
                                            "ALTER USER target SET STATUS ACTIVE SET PASSWORD 'denied-password-123' CHANGE NOT REQUIRED")
                                    .consume());
                    assertEquals(before, log.policyEvents());
                    system.run("REVOKE DENY SET USER STATUS ON DBMS FROM lifecycle")
                            .consume();
                    delegated.run("ALTER USER target SET STATUS ACTIVE").consume();
                    assertThrows(
                            Neo4jException.class,
                            () -> delegated
                                    .run("ALTER USER target SET HOME DATABASE other")
                                    .consume());
                    system.run("GRANT SET USER HOME DATABASE ON DBMS TO lifecycle")
                            .consume();
                    delegated.run("ALTER USER target SET HOME DATABASE other").consume();
                    assertThrows(
                            Neo4jException.class,
                            () -> delegated.run("RENAME USER target TO renamed").consume());
                    system.run("GRANT RENAME USER ON DBMS TO lifecycle").consume();
                    delegated.run("RENAME USER target TO renamed").consume();
                    admitted(server, "renamed", "updated-password-123", "other");
                    assertThrows(
                            Neo4jException.class, () -> admitted(server, "renamed", "updated-password-123", "neo4j"));
                    delegated.run("DROP USER renamed").consume();
                    assertThrows(
                            Neo4jException.class, () -> admitted(server, "renamed", "updated-password-123", "other"));
                    assertEquals("operator", log.policyEvents().getLast().get("actor"));
                }
            }
        }
    }

    @Test
    void privilegedNativeCredentialExportRoundTripsAndOrdinaryInspectionMasksIt(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            bootstrap(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                system.run(
                                "CYPHER 25 CREATE USER exported SET AUTH 'native' { SET PASSWORD $password SET PASSWORD CHANGE NOT REQUIRED } SET STATUS SUSPENDED SET HOME DATABASE other",
                                java.util.Map.of("password", PASSWORD))
                        .consume();
                var auth = system.run("SHOW USERS WITH AUTH YIELD user, auth WHERE user = 'exported' RETURN auth")
                        .single()
                        .get(0);
                assertEquals("***", auth.get("password").asString());
                var command = system.run(
                                "CYPHER 25 SHOW USERS AS COMMANDS YIELD user, command WHERE user = 'exported' RETURN command")
                        .single()
                        .get(0)
                        .asString();
                assertFalse(command.contains(PASSWORD));
                system.run("DROP USER exported").consume();
                system.run("CYPHER 25 " + command).consume();
                try (var suspended = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("exported", PASSWORD))) {
                    assertThrows(Neo4jException.class, suspended::verifyConnectivity);
                }
                system.run("ALTER USER exported SET STATUS ACTIVE").consume();
                admitted(server, "exported", PASSWORD, "other");
                var events = log.policyEvents().toString();
                assertFalse(events.contains(PASSWORD));
                assertFalse(events.contains("ENCRYPTED PASSWORD"));
                var encrypted = java.util.regex.Pattern.compile("SET ENCRYPTED PASSWORD '([^']+)'")
                        .matcher(command);
                assertTrue(encrypted.find(), "Native credential exports must contain an encrypted password");
                assertFalse(events.contains(encrypted.group(1)));
                assertFalse(events.contains(encrypted.group(1).split(",")[1]));
            }
        }
    }

    @Test
    void concurrentNativeHarnessInstancesKeepIndependentListeners() {
        try (var first = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build();
                var second = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build()) {
            bootstrap(first);
            bootstrap(second);
            admitted(first, "neo4j", PASSWORD, "neo4j");
            admitted(second, "neo4j", PASSWORD, "neo4j");
            assertNotEquals(first.boltURI(), second.boltURI());
        }
    }
}
