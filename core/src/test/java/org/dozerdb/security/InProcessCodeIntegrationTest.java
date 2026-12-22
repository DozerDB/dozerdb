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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.graphdb.event.TransactionEventListenerAdapter;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;

/**
 * Code that runs inside the server with a transaction of its own (a plugin's trigger, an embedded application)
 * has no user. As in Neo4j it has full access, in the default and in the hardened profile. What it changes in the
 * security policy takes effect for connected clients like an administrator's change, and is logged.
 */
class InProcessCodeIntegrationTest {
    private static final String ADMIN = "admin-password-123";
    private static final String OTHER = "other-password-123";

    /**
     * A trigger, as a plugin runs it: a transaction of its own after a client's commit, calling ordinary
     * procedures, an administrator procedure and a writing one, whoever caused it.
     */
    @ParameterizedTest(name = "hardened={0}")
    @ValueSource(booleans = {false, true})
    void anInProcessTriggerCallingProceduresIsTrustedWithFullAccess(boolean hardened, @TempDir Path home)
            throws Exception {
        var results = new CopyOnWriteArrayList<String>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        var listener = new TransactionEventListenerAdapter<Object>() {
            @Override
            public void afterCommit(TransactionData data, Object state, GraphDatabaseService database) {
                if (!data.createdNodes().iterator().hasNext()) return;
                try {
                    database.executeTransactionally(
                            "CALL dbms.queryJmx('java.lang:type=Runtime') YIELD name RETURN name",
                            Map.of(),
                            result -> results.add("jmx:" + result.next().get("name")));
                    database.executeTransactionally(
                            "CALL dbms.listConfig('server.bolt.enabled') YIELD name RETURN name",
                            Map.of(),
                            result -> results.add("config:" + result.next().get("name")));
                    database.executeTransactionally(
                            "CALL db.labels() YIELD label RETURN count(label) AS labels",
                            Map.of(),
                            result -> results.add("labels"));
                    try (var tx = database.beginTx()) {
                        tx.execute("CALL db.createLabel('TriggerMade')").close();
                        tx.commit();
                    }
                    results.add("created");
                } catch (Throwable failure) {
                    failures.add(failure);
                }
            }
        };
        try (var server = server(hardened, home);
                var admin = administrator(server, hardened)) {
            run(admin, "system", "CREATE USER limited SET PASSWORD $password CHANGE NOT REQUIRED", OTHER);
            run(admin, "system", "GRANT ROLE publisher TO limited", null);
            server.databaseManagementService().registerTransactionEventListener("neo4j", listener);
            run(admin, "neo4j", "CREATE (:Triggering)", null);
            try (var limited = driver(server, hardened, "limited", OTHER)) {
                run(limited, "neo4j", "CREATE (:Triggering)", null);
            }
        }
        assertTrue(failures.isEmpty(), "in-process code was refused: " + failures);
        var once = List.of("jmx:java.lang:type=Runtime", "config:server.bolt.enabled", "labels", "created");
        assertEquals(
                java.util.stream.Stream.concat(once.stream(), once.stream()).toList(), results);
    }

    /**
     * A user's rights taken away by in-process code end that user's open work, as when an administrator takes
     * them away, and the committed change is in the security log, attributed to in-process code.
     */
    @Test
    void anInProcessPolicyChangeEndsTheAffectedClientsAccessAndIsLogged(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server, false)) {
            var system = server.databaseManagementService().database("system");
            var changes = Map.of(
                    "revoked", "REVOKE ROLE publisher FROM revoked",
                    "dropped", "DROP USER dropped",
                    "suspended", "ALTER USER suspended SET STATUS SUSPENDED");
            var expected = Map.of("revoked", "REVOKE_ROLE", "dropped", "DROP_USER", "suspended", "SET_USER_STATUS");
            for (var user : changes.keySet()) {
                run(admin, "system", "CREATE USER " + user + " SET PASSWORD $password CHANGE NOT REQUIRED", OTHER);
                run(admin, "system", "GRANT ROLE publisher TO " + user, null);
            }
            for (var change : changes.entrySet()) {
                String user = change.getKey();
                int before = log.policyEvents().size();
                try (var driver = driver(server, false, user, OTHER);
                        var session = driver.session(SessionConfig.forDatabase("neo4j"));
                        var open = session.beginTransaction()) {
                    open.run("CREATE (:Written {by: $user})", Map.of("user", user))
                            .consume();
                    system.executeTransactionally(change.getValue());
                    // The open transaction was admitted under the policy that has just changed.
                    assertThrows(Neo4jException.class, open::commit, user);
                }
                try (var driver = driver(server, false, user, OTHER);
                        var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    assertThrows(
                            Neo4jException.class,
                            () -> session.run("CREATE (:Written)").consume(),
                            user);
                }
                var events = log.policyEvents();
                assertEquals(before + 1, events.size(), user + ": " + log.text());
                var event = SecurityLogFile.last(events);
                assertEquals("in-process", event.get("actor"), event.toString());
                assertEquals("in-process", event.get("provider"), event.toString());
                assertTrue(((String) event.get("action")).contains(expected.get(user)), event.toString());
                assertEquals("COMMITTED", event.get("outcome"));
                assertEquals(
                        ((Number) events.get(before - 1).get("policyRevision")).longValue() + 1,
                        ((Number) event.get("policyRevision")).longValue(),
                        "the change did not take the next policy revision");
                log.await("[in-process]: action=", expected.get(user), "outcome=COMMITTED");
            }
            try (var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        0,
                        session.run("MATCH (n:Written) RETURN count(n) AS written")
                                .single()
                                .get("written")
                                .asLong());
            }
            // The administrator, whose rights did not change, goes on working after its own next statement.
            run(admin, "system", "CREATE ROLE afterwards", null);
        }
    }

    /**
     * In-process code is trusted: the check that keeps a client from removing the last administrator does not
     * stop it, as nothing stops it in Neo4j. The change is logged.
     */
    @Test
    void inProcessCodeMayRemoveTheLastAdministrator(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server, false)) {
            var system = server.databaseManagementService().database("system");
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                assertThrows(Neo4jException.class, () -> session.run("REVOKE ROLE admin FROM neo4j")
                        .consume());
            }
            system.executeTransactionally("REVOKE ROLE admin FROM neo4j");
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                assertThrows(Neo4jException.class, () -> session.run("CREATE ROLE refused")
                        .consume());
            }
            log.await("[in-process]: action=", "REVOKE_ROLE", "outcome=COMMITTED");
            system.executeTransactionally("GRANT ROLE admin TO neo4j");
            run(admin, "system", "CREATE ROLE restored", null);
            assertEquals(1, log.matching("reason=LAST_ADMINISTRATOR").size(), log.text());
        }
    }

    /**
     * A password set by in-process code replaces the credential like an administrator's change: the user's
     * credential version is renewed, open work under the old one ends, and only the new password signs in.
     */
    @Test
    void anInProcessPasswordChangeRenewsTheCredentialVersion(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server, false)) {
            var system = server.databaseManagementService().database("system");
            run(admin, "system", "CREATE USER rotated SET PASSWORD $password CHANGE NOT REQUIRED", OTHER);
            run(admin, "system", "GRANT ROLE publisher TO rotated", null);
            String before = credentialVersion(system, "rotated");
            try (var driver = driver(server, false, "rotated", OTHER);
                    var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                open.run("CREATE (:Written)").consume();
                system.executeTransactionally(
                        "ALTER USER rotated SET PASSWORD $password CHANGE NOT REQUIRED",
                        Map.of("password", "rotated-password-456"));
                assertThrows(Neo4jException.class, open::commit);
            }
            String after = credentialVersion(system, "rotated");
            assertNotEquals(before, after, "the credential version was not renewed");
            try (var old = driver(server, false, "rotated", OTHER)) {
                assertThrows(Neo4jException.class, old::verifyConnectivity);
            }
            try (var renewed = driver(server, false, "rotated", "rotated-password-456")) {
                run(renewed, "neo4j", "CREATE (:Written)", null);
            }
            String line = log.await("[in-process]: action=", "SET_PASSWORD", "outcome=COMMITTED");
            assertFalse(log.text().contains("rotated-password-456") || line.contains(after), line);
        }
    }

    /**
     * In-process code that writes the policy record's label in the same transaction as a user change is not
     * taken for the server's own start-up: the change is published and logged.
     */
    @Test
    void anInProcessChangeThatAlsoCreatesAPolicyRecordIsStillPublishedAndLogged(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server, false)) {
            var system = server.databaseManagementService().database("system");
            run(admin, "system", "CREATE USER beside SET PASSWORD $password CHANGE NOT REQUIRED", OTHER);
            run(admin, "system", "GRANT ROLE publisher TO beside", null);
            int before = log.policyEvents().size();
            try (var driver = driver(server, false, "beside", OTHER);
                    var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    var open = session.beginTransaction()) {
                open.run("CREATE (:Written)").consume();
                try (var tx = system.beginTx()) {
                    tx.createNode(org.neo4j.graphdb.Label.label("DozerSecurityPolicy"))
                            .setProperty("id", "not-the-policy");
                    tx.findNode(org.neo4j.graphdb.Label.label("User"), "name", "beside")
                            .setProperty("suspended", true);
                    tx.commit();
                }
                assertThrows(Neo4jException.class, open::commit);
            }
            var events = log.policyEvents();
            assertEquals(before + 1, events.size(), log.text());
            assertEquals("in-process", SecurityLogFile.last(events).get("actor"));
            assertTrue(
                    ((String) SecurityLogFile.last(events).get("action")).contains("SET_USER_STATUS"),
                    events.toString());
        }
    }

    private static String credentialVersion(GraphDatabaseService system, String user) {
        try (var tx = system.beginTx()) {
            return (String) tx.findNode(org.neo4j.graphdb.Label.label("User"), "name", user)
                    .getProperty("dozerCredentialVersion", "initial");
        }
    }

    private static Neo4j server(boolean hardened, Path home) throws Exception {
        var builder = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true);
        if (hardened) {
            var imports = Files.createDirectories(home.resolve("import"));
            builder = builder.withConfig(DozerDbSettings.security_hardened, true)
                    .withConfig(GraphDatabaseSettings.routing_enabled, false)
                    .withConfig(BoltConnector.enabled, true)
                    .withConfig(BoltConnector.encryption_level, BoltConnector.EncryptionLevel.REQUIRED)
                    .withConfig(SslPolicyConfig.forScope(SslPolicyScope.BOLT).trust_expired, false)
                    .withConfig(SslPolicyConfig.forScope(SslPolicyScope.HTTPS).trust_expired, false)
                    // Neo4j 5.26 leaves hostname verification off unless set; the profile requires it.
                    .withConfig(SslPolicyConfig.forScope(SslPolicyScope.BOLT).verify_hostname, true)
                    .withConfig(SslPolicyConfig.forScope(SslPolicyScope.HTTPS).verify_hostname, true)
                    .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports);
        }
        return builder.build();
    }

    private static Driver driver(Neo4j server, boolean tls, String user, String password) {
        var address = server.boltURI().toString();
        return GraphDatabase.driver(
                tls ? address.replaceFirst("^bolt:", "bolt+ssc:") : address, AuthTokens.basic(user, password));
    }

    private static Driver administrator(Neo4j server, boolean tls) {
        try (var bootstrap = driver(server, tls, "neo4j", "neo4j");
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN))
                    .consume();
        }
        return driver(server, tls, "neo4j", ADMIN);
    }

    private static void run(Driver driver, String database, String statement, String password) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(statement, password == null ? Map.of() : Map.of("password", password))
                    .consume();
        }
    }
}
