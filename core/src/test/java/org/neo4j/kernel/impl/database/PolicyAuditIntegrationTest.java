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
import java.util.List;
import java.util.Map;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;

class PolicyAuditIntegrationTest {
    private static final String ADMIN = "admin-password-123";

    private static org.neo4j.harness.Neo4j server(SecurityLogFile log, Path data) {
        var builder = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration());
        if (data != null) builder.withConfig(GraphDatabaseSettings.data_directory, data);
        return builder.build();
    }

    private static org.neo4j.driver.Driver administrator(org.neo4j.harness.Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
            session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN + "'")
                    .consume();
        } catch (org.neo4j.driver.exceptions.AuthenticationException alreadyChanged) {
            // A later start of the same store.
        }
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN));
    }

    @Test
    void aCommittedPolicyChangeIsLoggedWithVersionedAttributionAndCorrelation(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = server(log, null);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER audited SET PASSWORD 'audit-canary-password-123' CHANGE NOT REQUIRED")
                    .consume();
            // Written before the statement returns: no waiting.
            var event = SecurityLogFile.last(log.policyEvents());
            assertEquals(2, ((Number) event.get("schemaVersion")).intValue());
            assertEquals(3, ((Number) event.get("policyRevision")).longValue());
            assertTrue(((String) event.get("action")).contains("CREATE_USER"), event.toString());
            assertEquals("neo4j", event.get("actor"));
            assertEquals("neo4j", event.get("authenticatedUser"));
            assertEquals("neo4j", event.get("executingUser"));
            assertNotEquals("unknown", event.get("principalId"));
            assertEquals("native", event.get("provider"));
            assertEquals("system", event.get("database"));
            assertEquals("COMMITTED", event.get("outcome"));
            assertEquals("POLICY_COMMIT", event.get("reason"));
            assertTrue(((String) event.get("connectionId")).startsWith("bolt-"));
            assertTrue(((String) event.get("transactionId")).startsWith("system-transaction-"));
            assertNotEquals("unknown", event.get("serverId"));
            // The release name of this line: the Neo4j 5.26 tag, then the DozerDB version.
            assertTrue(((String) event.get("distributionVersion")).matches("5\\.26\\.\\d+-\\d+\\.\\d+\\.\\d+"));
            assertEquals(List.of("native-policy"), event.get("resources"));
            assertFalse(((List<?>) event.get("targets")).isEmpty());
            assertFalse(event.containsKey("replay") || event.containsKey("deliveryAttempt"), event.toString());
            // The start-up event that made the first user an administrator came first.
            var bootstrap = log.policyEvents().get(0);
            assertEquals("BOOTSTRAP", bootstrap.get("action"));
            assertEquals("local-bootstrap", bootstrap.get("actor"));
            assertEquals(1, ((Number) bootstrap.get("policyRevision")).longValue());
            assertFalse(log.text().contains("audit-canary"));
            assertFalse(Files.readString(home.resolve("logs/security.json")).contains("audit-canary"));
        }
    }

    @Test
    void aCommittedPolicyChangeReachesTheTextAndTheStructuredLayout(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = server(log, null);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER logaudited SET PASSWORD 'log-canary-password-123' CHANGE NOT REQUIRED")
                    .consume();
            var event = SecurityLogFile.last(log.policyEvents());
            String id = (String) event.get("eventId");
            String line = log.await("eventId=" + id);
            assertTrue(line.startsWith("INFO  [neo4j]: action="), line);
            assertTrue(line.contains("policyRevision=3 outcome=COMMITTED targets=["), line);
            var entry = log.entries().stream()
                    .filter(e -> e.get("dozerdb") instanceof Map<?, ?> extension && id.equals(extension.get("eventId")))
                    .findFirst()
                    .orElseThrow();
            assertEquals("security", entry.get("type"));
            assertEquals("system", entry.get("database"));
            assertEquals("neo4j", entry.get("authenticatedUser"));
            assertEquals("neo4j", entry.get("executingUser"));
            assertEquals("INFO", entry.get("level"));
            assertFalse(log.text().contains("log-canary"));
        }
    }

    @Test
    void everySelectedPolicyMutationIsLoggedWithItsSemanticActionAndStableResources(@TempDir Path home)
            throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = server(log, null);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            long revision = 2;
            String principalId = null;
            for (var mutation : List.of(
                    new String[] {
                        "CREATE USER cataloguser SET PASSWORD 'catalog-canary-password-123' CHANGE NOT REQUIRED",
                        "CREATE_USER"
                    },
                    new String[] {"RENAME USER cataloguser TO catalogrenamed", "RENAME_USER"},
                    new String[] {"ALTER USER catalogrenamed SET STATUS SUSPENDED", "SET_USER_STATUS"},
                    new String[] {"ALTER USER catalogrenamed SET STATUS ACTIVE", "SET_USER_STATUS"},
                    new String[] {"ALTER USER catalogrenamed SET HOME DATABASE neo4j", "SET_HOME_DATABASE"},
                    new String[] {"ALTER USER catalogrenamed REMOVE HOME DATABASE", "REMOVE_HOME_DATABASE"},
                    // ALTER USER keeps the stored change requirement when the command omits it, and the 5.26
                    // kernel drops a write of an unchanged value: the next command would otherwise change
                    // nothing and log no event. The requirement is therefore set explicitly here.
                    new String[] {
                        "ALTER USER catalogrenamed SET PASSWORD 'catalog-next-canary-123' CHANGE REQUIRED",
                        "SET_PASSWORD"
                    },
                    new String[] {
                        "ALTER USER catalogrenamed SET PASSWORD CHANGE NOT REQUIRED", "SET_PASSWORD_CHANGE_REQUIRED"
                    },
                    new String[] {"CREATE ROLE catalogrole", "CREATE_ROLE"},
                    new String[] {"GRANT ROLE catalogrole TO catalogrenamed", "GRANT_ROLE"},
                    new String[] {"GRANT MATCH {*} ON GRAPH neo4j TO catalogrole", "ASSIGN_PRIVILEGE"},
                    new String[] {"DENY READ {classified} ON GRAPH neo4j NODES Secret TO catalogrole", "DENY_PRIVILEGE"
                    },
                    new String[] {
                        "REVOKE DENY READ {classified} ON GRAPH neo4j NODES Secret FROM catalogrole", "REMOVE_PRIVILEGE"
                    },
                    new String[] {"RENAME ROLE catalogrole TO catalogrenamedrole", "RENAME_ROLE"},
                    new String[] {"CREATE ROLE catalogcopy AS COPY OF catalogrenamedrole", "CREATE_ROLE"},
                    new String[] {"REVOKE ROLE catalogrenamedrole FROM catalogrenamed", "REVOKE_ROLE"},
                    new String[] {
                        "CREATE OR REPLACE USER catalogrenamed SET PASSWORD 'catalog-replacement-canary-123' CHANGE NOT REQUIRED",
                        "DROP_USER"
                    },
                    new String[] {"CREATE OR REPLACE ROLE catalogcopy", "DROP_ROLE"},
                    new String[] {"DROP ROLE catalogrenamedrole", "DROP_ROLE"},
                    new String[] {"DROP ROLE catalogcopy", "DROP_ROLE"},
                    new String[] {"DROP USER catalogrenamed", "DROP_USER"})) {
                system.run(mutation[0]).consume();
                var event = SecurityLogFile.last(log.policyEvents());
                assertEquals(++revision, ((Number) event.get("policyRevision")).longValue(), mutation[0]);
                assertTrue(((String) event.get("action")).contains(mutation[1]), event.toString());
                assertFalse(((List<?>) event.get("targets")).isEmpty());
                if (principalId == null) principalId = (String) event.get("principalId");
                assertEquals(principalId, event.get("principalId"));
                assertFalse(event.toString().contains("canary"));
                if (mutation[1].equals("DENY_PRIVILEGE")) {
                    String changes = event.get("changes").toString();
                    assertTrue(changes.contains("access=DENIED"), changes);
                    assertTrue(changes.contains("resource=classified"), changes);
                    assertTrue(changes.contains("scope=neo4j"), changes);
                }
            }
            assertEquals(revision, log.policyEvents().size(), "one event per policy transaction");
            assertFalse(log.text().contains("canary"));
        }
    }

    @Test
    void aRolledBackChangeLeavesNoEventAndNothingIsReplayedAtRestart(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var data = home.resolve("data");
        List<Object> written;
        try (var server = server(log, data);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE ROLE keptrole").consume();
            try (var transaction = system.beginTransaction()) {
                transaction.run("CREATE ROLE rolledbackrole").consume();
                transaction.rollback();
            }
            assertFalse(system.run("SHOW ROLES")
                    .list(row -> row.get("role").asString())
                    .contains("rolledbackrole"));
            written = log.policyEvents().stream()
                    .map(event -> event.get("eventId"))
                    .toList();
            assertEquals(3, written.size(), log.text());
        }
        try (var server = server(log, data);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    written,
                    log.policyEvents().stream()
                            .map(event -> event.get("eventId"))
                            .toList(),
                    "a restart wrote policy events again");
            system.run("CREATE ROLE afterrestart").consume();
            var event = SecurityLogFile.last(log.policyEvents());
            assertEquals(4, ((Number) event.get("policyRevision")).longValue());
            assertEquals(4, log.policyEvents().size());
        }
    }

    /** No policy change depends on the log: with the security logger switched off every change still commits. */
    @Test
    void aSecurityLogThatIsSwitchedOffRefusesNothing(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        Files.writeString(
                log.configuration(),
                Files.readString(log.configuration())
                        .replace("name=\"SecurityLogger\" level=\"INFO\"", "name=\"SecurityLogger\" level=\"OFF\""));
        try (var server = server(log, null);
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            for (int i = 0; i < 50; i++) system.run("CREATE ROLE unlogged" + i).consume();
            system.run("CREATE USER unlogged SET PASSWORD 'unlogged-password-123' CHANGE NOT REQUIRED")
                    .consume();
            system.run("GRANT ROLE unlogged1 TO unlogged").consume();
            system.run("CALL dbms.listConfig('server.bolt.enabled')").consume();
            assertTrue(system.run("SHOW ROLES")
                    .list(row -> row.get("role").asString())
                    .contains("unlogged49"));
            assertTrue(log.lines().isEmpty(), log.text());
        }
    }
}
