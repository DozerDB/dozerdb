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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;
import org.dozerdb.security.ProviderEvents;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Procedure;

class NativeSecurityIntegrationTest {
    /**
     * An ordinary plugin procedure that asks for the provider-event health source. The health source reports security
     * events outside the caller's access, so only an unrestricted plugin receives it.
     */
    public static final class HealthReader {
        @Context
        public ProviderEvents.HealthSource health;

        @Procedure(name = "plugin.health")
        public Stream<Count> health() {
            return Stream.of(new Count(health.snapshot() == null ? 0 : 1));
        }
    }

    public static final class Count {
        public long events;

        public Count(long events) {
            this.events = events;
        }
    }

    private static void installPlugin(Path plugins, Class<?>... classes) throws IOException {
        Files.createDirectories(plugins);
        try (var jar = new JarOutputStream(Files.newOutputStream(plugins.resolve("sandboxed-evidence.jar")))) {
            for (var type : classes) {
                var entry = type.getName().replace('.', '/') + ".class";
                try (var bytes = type.getClassLoader().getResourceAsStream(entry)) {
                    jar.putNextEntry(new JarEntry(entry));
                    jar.write(bytes.readAllBytes());
                    jar.closeEntry();
                }
            }
        }
    }

    private static void rotateBootstrapPassword(org.neo4j.harness.Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                    .consume();
        } catch (RuntimeException failure) {
            server.printLogs(System.out);
            throw failure;
        }
    }

    @Test
    void authenticatedReaderReadsButCannotWriteOrAdminister() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                system.run("CREATE USER reader1 SET PASSWORD 'reader-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO reader1").consume();
                graph.run("CREATE (:Probe {value: 42})").consume();
                try (var reader = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("reader1", "reader-password-123"));
                        var readGraph = reader.session(SessionConfig.forDatabase("neo4j"));
                        var readSystem = reader.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            42,
                            readGraph
                                    .run("MATCH (n:Probe) RETURN n.value AS value")
                                    .single()
                                    .get("value")
                                    .asInt());
                    for (String mutation : List.of(
                            "CREATE (:Probe {value: 99})",
                            "MATCH (n:Probe) SET n.value = 99",
                            "MATCH (n:Probe) DELETE n",
                            "MERGE (:Probe {value: 99})",
                            "CREATE INDEX deniedIndex FOR (n:Probe) ON (n.value)")) {
                        assertEquals(
                                "Neo.ClientError.Security.Forbidden",
                                assertThrows(
                                                ClientException.class,
                                                () -> readGraph.run(mutation).consume())
                                        .code(),
                                mutation);
                    }
                    assertThrows(
                            ClientException.class,
                            () -> readSystem.run("GRANT ROLE admin TO reader1").consume());
                    assertThrows(
                            ClientException.class,
                            () -> readSystem.run("SHOW USERS").consume());
                    assertThrows(
                            ClientException.class,
                            () -> readSystem
                                    .run("CREATE USER intruder SET PASSWORD 'intruder-password-123'")
                                    .consume());
                    assertThrows(
                            ClientException.class,
                            () -> readSystem.run("MATCH (n) DETACH DELETE n").consume());
                }
                assertEquals(
                        1,
                        graph.run("MATCH (n:Probe) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertEquals(2, system.run("SHOW USERS").list().size());
            }
        }
    }

    @Test
    void policyChangesAreLoggedWithoutCredentials(@TempDir Path home) throws IOException {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER evidenceReader SET PASSWORD 'secret-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO evidenceReader").consume();
                var events = log.policyEvents();
                assertEquals(4, events.size());
                assertEquals("neo4j", events.get(3).get("actor"));
                assertEquals("GRANT_ROLE", events.get(3).get("action"));
                assertEquals(4, ((Number) events.get(3).get("policyRevision")).longValue());
                assertFalse(log.text().contains("secret-canary"));
            }
        }
    }

    @ParameterizedTest(name = "unrestricted={0}")
    @ValueSource(booleans = {false, true})
    void healthSourceReachesOnlyUnrestrictedPlugins(boolean unrestricted, @TempDir Path plugins) throws IOException {
        installPlugin(plugins, HealthReader.class, Count.class);
        var builder = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.plugin_dir, plugins);
        if (unrestricted) {
            builder.withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("plugin.health"));
        }
        try (var server = builder.build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                if (unrestricted) {
                    // The operator's explicit unrestricted listing is the trust decision that grants the component.
                    assertEquals(
                            1,
                            graph.run("CALL plugin.health()")
                                    .single()
                                    .get("events")
                                    .asLong());
                } else {
                    // Even the administrator gets no rows: the sandboxed plugin is not given the source.
                    var refusal = assertThrows(
                            ClientException.class,
                            () -> graph.run("CALL plugin.health()").list());
                    assertTrue(
                            refusal.getMessage().contains("sandboxed and has dependencies outside of the sandbox"),
                            refusal.getMessage());
                }
                // The built-in administrator procedure keeps receiving the source either way.
                assertEquals(
                        1,
                        system.run("CALL dozerdb.security.authenticationHealth() YIELD status RETURN count(*) AS rows")
                                .single()
                                .get("rows")
                                .asLong());
            }
        }
    }

    @Test
    void unknownPersistedPrivilegeRefusesAuthorization() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER incompatible SET PASSWORD 'reader-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO incompatible").consume();
                try (var reader = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("incompatible", "reader-password-123"));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1,
                            graph.run("RETURN 1 AS value").single().get("value").asInt());
                }
                // Approved persistence seam: a future privilege action must not be silently ignored.
                try (var tx =
                        server.databaseManagementService().database("system").beginTx()) {
                    var role = tx.findNode(org.neo4j.graphdb.Label.label("DozerSecurityRole"), "name", "reader");
                    try (var links = role.getRelationships(
                            org.neo4j.graphdb.Direction.OUTGOING,
                            org.neo4j.graphdb.RelationshipType.withName("DOZER_PRIVILEGE"))) {
                        links.iterator().next().getEndNode().setProperty("action", "FUTURE_ACTION");
                    }
                    tx.commit();
                }
                try (var reader = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("incompatible", "reader-password-123"));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
                    assertThrows(
                            org.neo4j.driver.exceptions.Neo4jException.class,
                            () -> graph.run("RETURN 1").consume());
                }
                assertEquals(2, system.run("SHOW USERS").list().size());
            }
        }
    }

    @Test
    void userTagsAreRejectedWithoutChangingUsersOrLoggingAChange(@TempDir Path home) throws IOException {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                var users = system.run("SHOW USERS").list();
                var events = log.policyEvents();
                var failure = assertThrows(
                        ClientException.class,
                        () -> system.run(
                                        "CYPHER 25 CREATE USER tagged SET PASSWORD 'tagged-password-123' SET TAGS 'sensitive'")
                                .consume());
                assertTrue(failure.getMessage().contains("Unsupported native security mutation"), failure.getMessage());
                assertEquals(users, system.run("SHOW USERS").list());
                assertEquals(events, log.policyEvents());
            }
        }
    }

    @Test
    void unimplementedSecurityMutationsAreRejectedBeforeEffects(@TempDir Path home) throws IOException {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER retained SET PASSWORD 'retained-password-123' CHANGE NOT REQUIRED")
                        .consume();
                for (String query : List.of(
                        "CREATE IMMUTABLE ROLE custom",
                        "GRANT IMPERSONATE (retained) ON DBMS TO reader",
                        "GRANT CREATE COMPOSITE DATABASE ON DBMS TO reader",
                        "DENY MERGE {*} ON GRAPH * TO reader")) {
                    assertThrows(
                            org.neo4j.driver.exceptions.Neo4jException.class,
                            () -> system.run(query).consume(),
                            query);
                }
                assertEquals(2, system.run("SHOW USERS").list().size());
                assertEquals(3, log.policyEvents().size());
            }
        }
    }

    @Test
    void restartRetainsCredentialsMembershipAndRevisionAndLogsNothingAgain(@TempDir Path data, @TempDir Path home)
            throws IOException {
        var log = SecurityLogFile.in(home.resolve("logs"));
        List<Object> eventIds;
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                system.run("CREATE USER durable SET PASSWORD 'durable-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO durable").consume();
                graph.run("CREATE (:Durable {value: 42})").consume();
                eventIds = log.policyEvents().stream()
                        .map(event -> event.get("eventId"))
                        .toList();
                assertEquals(4, eventIds.size());
            }
        }
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                var reader =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.basic("durable", "durable-password-123"));
                var system = admin.session(SessionConfig.forDatabase("system"));
                var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
            // Nothing is replayed: the restart wrote no policy event.
            assertEquals(
                    eventIds,
                    log.policyEvents().stream()
                            .map(event -> event.get("eventId"))
                            .toList());
            assertEquals(
                    42,
                    graph.run("MATCH (n:Durable) RETURN n.value AS value")
                            .single()
                            .get("value")
                            .asInt());
            assertThrows(
                    ClientException.class,
                    () -> graph.run("MATCH (n:Durable) DELETE n").consume());
            // The revision survived: the next change continues from it.
            system.run("CREATE ROLE afterrestart").consume();
            assertEquals(5, ((Number) log.policyEvents().getLast().get("policyRevision")).longValue());
        }
    }

    @Test
    void unsupportedPolicyVersionRefusesStartup(@TempDir Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            // Controlled persisted-state incompatibility, not a network-accessible mutation path.
            org.dozerdb.security.PolicyStoreFault.inject(
                    server.databaseManagementService(), node -> node.setProperty("schema", 99));
        }
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.data_directory, data)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .build()) {
                fail("An unsupported policy schema must not admit workloads");
            }
        });
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) messages.append(cause.getMessage());
        assertTrue(messages.toString().contains("Unsupported DozerDB security policy schema"), messages.toString());
    }

    @Test
    void legacyUsersAreNotSilentlyPromotedInTheHardenedProfile(@TempDir Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER legacy SET PASSWORD 'legacy-password-123' CHANGE NOT REQUIRED")
                    .consume();
        }
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.data_directory, data)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    // The profile with every client connector off: the start must be refused before any serves.
                    .withConfig(org.neo4j.configuration.DozerDbSettings.security_hardened, true)
                    .withConfig(GraphDatabaseSettings.routing_enabled, false)
                    .withConfig(org.neo4j.configuration.connectors.BoltConnector.enable_discovery, false)
                    .withConfig(org.neo4j.configuration.GraphDatabaseInternalSettings.enable_aura_profile, false)
                    .withConfig(org.neo4j.configuration.connectors.BoltConnector.enabled, false)
                    .withConfig(GraphDatabaseSettings.allow_file_urls, false)
                    .build()) {
                fail("Legacy users require explicit migration before workload admission");
            }
        });
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) messages.append(cause.getMessage());
        assertTrue(
                messages.toString().contains("Explicit native user-to-role migration is required"),
                messages.toString());
    }

    @Test
    void publicOnlyUserHasHomeAccessWithoutGraphRights() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            rotateBootstrapPassword(server);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                system.run("CREATE USER unassigned SET PASSWORD 'unassigned-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("CREATE DATABASE other").consume();
                graph.run("CREATE (:Hidden)").consume();
            }
            try (var unassigned = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("unassigned", "unassigned-password-123"));
                    var home = unassigned.session(SessionConfig.forDatabase("neo4j"));
                    var other = unassigned.session(SessionConfig.forDatabase("other"))) {
                assertEquals(
                        1, home.run("RETURN 1 AS value").single().get("value").asInt());
                assertEquals(
                        0,
                        home.run("MATCH (n) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                assertThrows(ClientException.class, () -> other.run("RETURN 1").consume());
            }
        }
    }
}
