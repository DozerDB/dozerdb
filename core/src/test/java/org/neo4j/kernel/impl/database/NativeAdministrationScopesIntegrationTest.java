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
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.DozerDbBuilders;

class NativeAdministrationScopesIntegrationTest {
    @Test
    void schemaOperationsRequireTheirOwnGrantsAndCannotCreateNamesOrData() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var graph = worker.session(SessionConfig.forDatabase("neo4j"));
                var adminGraph = f.admin.session(SessionConfig.forDatabase("neo4j"))) {
            adminGraph.run("CREATE (:Existing {value:1})").consume();
            String createIndex = "CREATE INDEX scoped_index FOR (n:Existing) ON (n.value)";
            String createConstraint = "CREATE CONSTRAINT scoped_constraint FOR (n:Existing) REQUIRE n.value IS UNIQUE";
            denied(graph, createIndex);
            denied(graph, createConstraint);
            denied(graph, "SHOW INDEXES");
            denied(graph, "SHOW CONSTRAINTS");
            f.grant("CREATE INDEX ON DATABASE neo4j");
            graph.run(createIndex).consume();
            denied(graph, "DROP INDEX scoped_index");
            denied(graph, createConstraint);
            denied(graph, "CREATE INDEX unknown_name FOR (n:Unknown) ON (n.value)");
            denied(graph, "CREATE (:Existing {value:2})");
            f.grant("SHOW INDEX ON DATABASE neo4j");
            assertTrue(graph.run("SHOW INDEXES YIELD name RETURN name")
                    .list(r -> r.get(0).asString())
                    .contains("scoped_index"));
            f.grant("DROP INDEX ON DATABASE neo4j");
            graph.run("DROP INDEX scoped_index").consume();
            f.grant("CREATE CONSTRAINT ON DATABASE neo4j");
            graph.run(createConstraint).consume();
            denied(graph, "DROP CONSTRAINT scoped_constraint");
            f.grant("SHOW CONSTRAINT ON DATABASE neo4j");
            assertEquals(
                    List.of("scoped_constraint"),
                    graph.run("SHOW CONSTRAINTS YIELD name RETURN name")
                            .list(r -> r.get(0).asString()));
            f.grant("DROP CONSTRAINT ON DATABASE neo4j");
            f.system.run("DENY DROP CONSTRAINT ON DATABASE neo4j TO scoped").consume();
            denied(graph, "DROP CONSTRAINT scoped_constraint");
            assertEquals(1, adminGraph.run("SHOW CONSTRAINTS").list().size());
            f.system
                    .run("REVOKE DENY DROP CONSTRAINT ON DATABASE neo4j FROM scoped")
                    .consume();
            graph.run("DROP CONSTRAINT scoped_constraint").consume();
        }
    }

    @Test
    void newLabelTypeAndPropertyNamesRequireIndependentAuthority() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var graph = worker.session(SessionConfig.forDatabase("neo4j"));
                var adminGraph = f.admin.session(SessionConfig.forDatabase("neo4j"))) {
            adminGraph
                    .run("CREATE (:Existing {value:1})-[:EXISTING]->(:Existing)")
                    .consume();
            f.grant("WRITE ON GRAPH neo4j");
            graph.run("CREATE (:Existing {value:2})-[:EXISTING]->(:Existing)").consume();
            denied(graph, "CREATE (:NewLabel)");
            denied(graph, "CREATE (:Existing)-[:NEW_TYPE]->(:Existing)");
            denied(graph, "CREATE (:Existing {newKey:1})");
            f.grant("CREATE NEW NODE LABEL ON DATABASE neo4j");
            graph.run("CREATE (:NewLabel)").consume();
            denied(graph, "CREATE (:Existing)-[:NEW_TYPE]->(:Existing)");
            denied(graph, "CREATE (:Existing {newKey:1})");
            f.grant("CREATE NEW RELATIONSHIP TYPE ON DATABASE neo4j");
            graph.run("CREATE (:Existing)-[:NEW_TYPE]->(:Existing)").consume();
            denied(graph, "CREATE (:Existing {newKey:1})");
            f.grant("CREATE NEW PROPERTY NAME ON DATABASE neo4j");
            graph.run("CREATE (:Existing {newKey:1})").consume();
            f.system.run("DENY NAME MANAGEMENT ON DATABASE neo4j TO scoped").consume();
            denied(graph, "CREATE (:DeniedLabel)");
            denied(graph, "CREATE (:Existing)-[:DENIED_TYPE]->(:Existing)");
            denied(graph, "CREATE (:Existing {deniedKey:1})");
            assertEquals(
                    0,
                    adminGraph
                            .run("MATCH (n:DeniedLabel) RETURN count(n)")
                            .single()
                            .get(0)
                            .asInt());
            assertEquals(
                    0,
                    adminGraph
                            .run("MATCH ()-[r:DENIED_TYPE]->() RETURN count(r)")
                            .single()
                            .get(0)
                            .asInt());
            assertEquals(
                    0,
                    adminGraph
                            .run("MATCH (n) WHERE n.deniedKey IS NOT NULL RETURN count(n)")
                            .single()
                            .get(0)
                            .asInt());
        }
    }

    @Test
    void settingInspectionUsesItsOwnGlobAndDenyAuthority() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var graph = worker.session(SessionConfig.forDatabase("neo4j"))) {
            assertTrue(graph.run("SHOW SETTINGS").list().isEmpty());
            f.grant("SHOW SETTING db.logs.query.* ON DBMS");
            assertFalse(graph.run("SHOW SETTINGS YIELD name RETURN name").list().isEmpty());
            assertTrue(graph
                    .run("SHOW SETTINGS YIELD name RETURN name")
                    .list(r -> r.get(0).asString())
                    .stream()
                    .allMatch(name -> name.startsWith("db.logs.query.")));
            f.system
                    .run("DENY SHOW SETTING db.logs.query.enabled ON DBMS TO scoped")
                    .consume();
            assertTrue(graph.run("SHOW SETTINGS 'db.logs.query.enabled'").list().isEmpty());
            assertFalse(
                    graph.run("SHOW SETTINGS 'db.logs.query.threshold'").list().isEmpty());
            denied(graph, "CREATE (:NoWrite)");
        }
    }

    @Test
    void transactionInspectionAndTerminationRespectUserAndDatabaseScopesWhileSelfServiceRemains() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var inspection = worker.session(SessionConfig.forDatabase("system"));
                var ownSession = worker.session(SessionConfig.forDatabase("neo4j"));
                var otherSession = f.admin.session(SessionConfig.forDatabase("neo4j"));
                var targets = new CurrentTransactionTargets(ownSession, otherSession)) {
            assertTrue(inspection
                    .run("SHOW TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                    .list()
                    .isEmpty());
            targets.other.run("RETURN 1").consume();
            assertEquals(
                    "Transaction not found.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("message")
                            .asString());
            targets.other.run("RETURN 1").consume();
            f.grant("SHOW TRANSACTION (neo4j) ON DATABASE neo4j");
            targets.refresh();
            assertEquals(
                    "neo4j",
                    inspection
                            .run("SHOW TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("username")
                            .asString());
            f.system
                    .run("DENY SHOW TRANSACTION (*) ON DATABASE neo4j TO scoped")
                    .consume();
            targets.refresh();
            assertTrue(inspection
                    .run("SHOW TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                    .list()
                    .isEmpty());
            assertEquals(
                    "worker",
                    inspection
                            .run("SHOW TRANSACTIONS $id", java.util.Map.of("id", targets.ownId))
                            .single()
                            .get("username")
                            .asString());
            f.grant("TERMINATE TRANSACTION (worker) ON DATABASE neo4j");
            targets.refresh();
            targets.other.run("RETURN 1").consume();
            assertEquals(
                    "Transaction not found.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("message")
                            .asString());
            f.grant("TERMINATE TRANSACTION (neo4j) ON DATABASE system");
            targets.refresh();
            targets.other.run("RETURN 1").consume();
            assertEquals(
                    "Transaction not found.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("message")
                            .asString());
            f.grant("TERMINATE TRANSACTION (neo4j) ON DATABASE neo4j");
            targets.refresh();
            f.system
                    .run("DENY TERMINATE TRANSACTION (neo4j) ON DATABASE neo4j TO scoped")
                    .consume();
            targets.refresh();
            targets.other.run("RETURN 1").consume();
            assertEquals(
                    "Transaction not found.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("message")
                            .asString());
            targets.other.run("RETURN 1").consume();
            f.system
                    .run("REVOKE DENY TERMINATE TRANSACTION (neo4j) ON DATABASE neo4j FROM scoped")
                    .consume();
            targets.refresh();
            assertEquals(
                    "Transaction terminated.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.otherId))
                            .single()
                            .get("message")
                            .asString());
            assertThrows(
                    ClientException.class, () -> targets.other.run("RETURN 1").consume());
            f.system
                    .run("DENY TERMINATE TRANSACTION (*) ON DATABASE * TO scoped")
                    .consume();
            targets.refresh();
            assertEquals(
                    "Transaction terminated.",
                    inspection
                            .run("TERMINATE TRANSACTIONS $id", java.util.Map.of("id", targets.ownId))
                            .single()
                            .get("message")
                            .asString());
            assertThrows(
                    ClientException.class, () -> targets.own.run("RETURN 1").consume());
        }
    }

    @Test
    void databaseLifecycleIsIndependentOfAccessAndGraphAuthority() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var system = worker.session(SessionConfig.forDatabase("system"))) {
            f.system.run("CREATE DATABASE scopeddb").consume();
            f.system.run("CREATE DATABASE scopeddb2").consume();
            denied(system, "STOP DATABASE scopeddb");
            denied(system, "DROP DATABASE scopeddb");
            denied(system, "CREATE DATABASE forbidden");
            assertEquals(
                    "online",
                    f.system
                            .run("SHOW DATABASE scopeddb YIELD requestedStatus RETURN requestedStatus")
                            .single()
                            .get(0)
                            .asString());
            f.grant("STOP ON DATABASE scopeddb");
            system.run("STOP DATABASE scopeddb").consume();
            assertEquals(
                    "offline",
                    f.system
                            .run("SHOW DATABASE scopeddb YIELD requestedStatus RETURN requestedStatus")
                            .single()
                            .get(0)
                            .asString());
            denied(system, "START DATABASE scopeddb");
            f.grant("START ON DATABASE scopeddb");
            system.run("START DATABASE scopeddb").consume();
            assertEquals(
                    "online",
                    f.system
                            .run("SHOW DATABASE scopeddb YIELD requestedStatus RETURN requestedStatus")
                            .single()
                            .get(0)
                            .asString());
            denied(system, "STOP DATABASE neo4j");
            f.grant("CREATE DATABASE ON DBMS");
            system.run("CREATE DATABASE createddb").consume();
            assertFalse(f.system.run("SHOW DATABASE createddb").list().isEmpty());
            denied(system, "DROP DATABASE createddb");
            f.grant("DROP DATABASE ON DBMS");
            system.run("DROP DATABASE createddb").consume();
            assertTrue(f.system.run("SHOW DATABASE createddb").list().isEmpty());
            // A HOME grant alone covers the caller's home database, here the default one.
            f.grant("STOP ON HOME DATABASE");
            system.run("STOP DATABASE neo4j").consume();
            denied(system, "START DATABASE neo4j");
            f.grant("START ON HOME DATABASE");
            system.run("START DATABASE neo4j").consume();
            assertEquals(
                    "online",
                    f.system
                            .run("SHOW DATABASE neo4j YIELD requestedStatus RETURN requestedStatus")
                            .single()
                            .get(0)
                            .asString());
            denied(system, "STOP DATABASE scopeddb2");
        }
    }

    @Test
    void databaseAccessModeChangesRequireTheirPrivilegeBeforeTakingEffect() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var system = worker.session(SessionConfig.forDatabase("system"));
                var graph = f.admin.session(SessionConfig.forDatabase("neo4j"))) {
            // 5.26 scopes these privileges to the DBMS; a database-scoped form is not in its grammar.
            assertThrows(ClientException.class, () -> f.system
                    .run("GRANT SET DATABASE ACCESS ON DATABASE neo4j TO scoped")
                    .consume());
            denied(system, "ALTER DATABASE neo4j SET ACCESS READ ONLY");
            assertEquals("read-write", access(f));
            f.grant("SET DATABASE ACCESS ON DBMS");
            system.run("ALTER DATABASE neo4j SET ACCESS READ ONLY").consume();
            assertEquals("read-only", access(f));
            assertThrows(ClientException.class, () -> graph.run("CREATE (:BlockedByReadOnly)")
                    .consume());
            f.system.run("DENY SET DATABASE ACCESS ON DBMS TO scoped").consume();
            denied(system, "ALTER DATABASE neo4j SET ACCESS READ WRITE");
            assertEquals("read-only", access(f));
            f.system.run("REVOKE DENY SET DATABASE ACCESS ON DBMS FROM scoped").consume();
            system.run("ALTER DATABASE neo4j SET ACCESS READ WRITE").consume();
            graph.run("CREATE (:WritableAgain)").consume();
            assertEquals("read-write", access(f));
            // ALTER DATABASE implies SET DATABASE ACCESS, and its denial defeats the narrower grant.
            f.system.run("REVOKE GRANT SET DATABASE ACCESS ON DBMS FROM scoped").consume();
            denied(system, "ALTER DATABASE neo4j SET ACCESS READ ONLY");
            f.grant("ALTER DATABASE ON DBMS");
            system.run("ALTER DATABASE neo4j SET ACCESS READ ONLY").consume();
            assertEquals("read-only", access(f));
            f.grant("SET DATABASE ACCESS ON DBMS");
            f.system.run("DENY ALTER DATABASE ON DBMS TO scoped").consume();
            denied(system, "ALTER DATABASE neo4j SET ACCESS READ WRITE");
            assertEquals("read-only", access(f));
            var missing = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> f.system
                    .run("ALTER DATABASE absent SET ACCESS READ ONLY")
                    .consume());
            assertTrue(missing.getMessage().contains("absent"), missing.getMessage());
            f.system.run("ALTER DATABASE absent IF EXISTS SET ACCESS READ ONLY").consume();
        }
    }

    private static String access(Fixture f) {
        return f.system
                .run("SHOW DATABASE neo4j YIELD access RETURN access")
                .single()
                .get(0)
                .asString();
    }

    @Test
    void deploymentBlocksStillRefuseAdministratorsBeforeLifecycleEffects() {
        try (var f = new Fixture(true)) {
            for (String command : List.of(
                    "CREATE DATABASE blockeddb",
                    "DROP DATABASE neo4j",
                    "START DATABASE neo4j",
                    "STOP DATABASE neo4j",
                    "ALTER DATABASE neo4j SET ACCESS READ ONLY")) {
                var failure = assertThrows(
                        ClientException.class, () -> f.system.run(command).consume(), command);
                assertTrue(failure.getMessage().contains("blocked"), failure.getMessage());
            }
            assertEquals(
                    "online",
                    f.system
                            .run("SHOW DATABASE neo4j YIELD requestedStatus RETURN requestedStatus")
                            .single()
                            .get(0)
                            .asString());
            assertEquals(
                    "read-write",
                    f.system
                            .run("SHOW DATABASE neo4j YIELD access RETURN access")
                            .single()
                            .get(0)
                            .asString());
            assertTrue(f.system.run("SHOW DATABASE blockeddb").list().isEmpty());
        }
    }

    @Test
    void accessAdmissionHomeAndSystemRemainIndependentFromGraphGrants() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var system = worker.session(SessionConfig.forDatabase("system"));
                var home = worker.session(SessionConfig.forDatabase("neo4j"));
                var other = worker.session(SessionConfig.forDatabase("otherdb"))) {
            f.system.run("CREATE DATABASE otherdb").consume();
            home.run("RETURN 1").consume();
            denied(other, "RETURN 1");
            f.grant("MATCH {*} ON GRAPH otherdb");
            denied(other, "MATCH (n) RETURN n");
            f.grant("ACCESS ON DATABASE otherdb");
            other.run("RETURN 1").consume();
            f.system.run("DENY ACCESS ON DATABASE otherdb TO scoped").consume();
            denied(other, "RETURN 1");
            f.system.run("REVOKE DENY ACCESS ON DATABASE otherdb FROM scoped").consume();
            f.system.run("REVOKE GRANT ACCESS ON DATABASE otherdb FROM scoped").consume();
            f.system.run("ALTER USER worker SET HOME DATABASE otherdb").consume();
            other.run("RETURN 1").consume();
            denied(home, "RETURN 1");
            f.system.run("DENY ACCESS ON DATABASE * TO scoped").consume();
            denied(other, "RETURN 1");
            system.run("SHOW CURRENT USER").consume();
            assertThrows(ClientException.class, () -> system.run("MATCH (n) DELETE n")
                    .consume());
            assertTrue(system.run("SHOW DATABASES YIELD name RETURN name")
                    .list(r -> r.get(0).asString())
                    .contains("system"));
        }
    }

    @Test
    void unsupportedDistributedCommandsAndGrantsNeverCreateOrdinaryDatabases() {
        try (var f = new Fixture()) {
            var before = f.system
                    .run("SHOW DATABASES YIELD name RETURN name ORDER BY name")
                    .list();
            for (String command : List.of(
                    "CREATE COMPOSITE DATABASE composite",
                    "CREATE ALIAS localalias FOR DATABASE neo4j",
                    "CREATE ALIAS remotealias FOR DATABASE remote AT 'neo4j://localhost:9999' USER remote PASSWORD 'secret-value'",
                    "ENABLE SERVER 'server-id'",
                    "GRANT COMPOSITE DATABASE MANAGEMENT ON DBMS TO scoped",
                    "GRANT SERVER MANAGEMENT ON DBMS TO scoped",
                    "GRANT ALIAS MANAGEMENT ON DBMS TO scoped")) {
                var failure = assertThrows(
                        ClientException.class, () -> f.system.run(command).consume(), command);
                assertTrue(
                        failure.getMessage().toLowerCase().contains("unsupported"),
                        command + ": " + failure.getMessage());
            }
            assertEquals(
                    before,
                    f.system
                            .run("SHOW DATABASES YIELD name RETURN name ORDER BY name")
                            .list());
        }
    }

    @Test
    void lifecycleMutationRetainsTheAuthenticatedActor() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var system = worker.session(SessionConfig.forDatabase("system"))) {
            f.grant("DATABASE MANAGEMENT ON DBMS");
            f.grant("START ON DATABASE *");
            f.grant("STOP ON DATABASE *");
            var actors = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var listener = new org.neo4j.graphdb.event.TransactionEventListenerAdapter<Void>() {
                @Override
                public Void beforeCommit(
                        org.neo4j.graphdb.event.TransactionData data,
                        org.neo4j.graphdb.Transaction tx,
                        org.neo4j.graphdb.GraphDatabaseService database) {
                    boolean databaseChange = false;
                    for (var property : data.assignedNodeProperties())
                        databaseChange |= property.key().equals("status")
                                || property.key().equals("access")
                                || property.key().equals("name")
                                        && property.value().equals("actorproof");
                    for (var property : data.removedNodeProperties())
                        databaseChange |= property.key().equals("name")
                                && property.previouslyCommittedValue().equals("actorproof");
                    if (databaseChange) actors.add(data.username());
                    return null;
                }
            };
            var listeners = ((org.neo4j.kernel.internal.GraphDatabaseAPI)
                            f.server.databaseManagementService().database("system"))
                    .getDependencyResolver()
                    .resolveDependency(org.neo4j.kernel.internal.event.GlobalTransactionEventListeners.class);
            listeners.registerTransactionEventListener("system", listener);
            try {
                system.run("CREATE DATABASE actorproof").consume();
                system.run("STOP DATABASE actorproof").consume();
                system.run("START DATABASE actorproof").consume();
                system.run("ALTER DATABASE actorproof SET ACCESS READ ONLY").consume();
                system.run("DROP DATABASE actorproof").consume();
            } finally {
                listeners.unregisterTransactionEventListener("system", listener);
            }
            assertEquals(List.of("worker", "worker", "worker", "worker", "worker"), actors);
        }
    }

    @Test
    void defaultLanguageIsNotPartOfThisLinesGrammarAndChangesNothing() {
        try (var f = new Fixture()) {
            var before = f.system
                    .run("SHOW DATABASES YIELD name, access RETURN * ORDER BY name")
                    .list();
            for (String command : List.of(
                    "CREATE DATABASE languageproof DEFAULT LANGUAGE CYPHER 25",
                    "ALTER DATABASE neo4j SET DEFAULT LANGUAGE CYPHER 25",
                    "ALTER DATABASE neo4j SET ACCESS READ ONLY SET DEFAULT LANGUAGE CYPHER 25",
                    "GRANT SET DATABASE DEFAULT LANGUAGE ON DATABASE neo4j TO scoped")) {
                var failure = assertThrows(
                        ClientException.class, () -> f.system.run(command).consume(), command);
                assertEquals("Neo.ClientError.Statement.SyntaxError", failure.code(), command);
            }
            assertEquals(
                    before,
                    f.system
                            .run("SHOW DATABASES YIELD name, access RETURN * ORDER BY name")
                            .list());
        }
    }

    @Test
    void cdcOptionsAndTheirStandalonePrivilegeAreExplicitlyUnsupportedWithoutEffects() {
        try (var f = new Fixture()) {
            var before = f.system
                    .run("SHOW DATABASE neo4j YIELD access, options RETURN *")
                    .single()
                    .asMap();
            var policyBefore = f.system.run("SHOW ROLE scoped PRIVILEGES").list();
            for (String command : List.of(
                    "ALTER DATABASE neo4j SET OPTION txLogEnrichment 'FULL'",
                    "ALTER DATABASE neo4j REMOVE OPTION txLogEnrichment",
                    "ALTER DATABASE neo4j SET ACCESS READ ONLY SET OPTION txLogEnrichment 'DIFF'",
                    "CREATE DATABASE cdcdb OPTIONS {txLogEnrichment:'FULL'}")) {
                var failure = assertThrows(
                        ClientException.class, () -> f.system.run(command).consume(), command);
                assertTrue(failure.getMessage().contains("CDC"), command + ": " + failure.getMessage());
            }
            assertEquals(
                    before,
                    f.system
                            .run("SHOW DATABASE neo4j YIELD access, options RETURN *")
                            .single()
                            .asMap());
            assertEquals(
                    policyBefore, f.system.run("SHOW ROLE scoped PRIVILEGES").list());
        }
    }

    @Test
    void parameterizedLifecycleNamesUseTheSameNormalizedScopeAsAdmission() {
        try (var f = new Fixture();
                var worker = f.user("worker");
                var system = worker.session(SessionConfig.forDatabase("system"))) {
            f.system.run("CREATE DATABASE normalized").consume();
            f.grant("STOP ON DATABASE normalized");
            f.grant("START ON DATABASE normalized");
            system.run("STOP DATABASE $name", java.util.Map.of("name", "NORMALIZED"))
                    .consume();
            system.run("START DATABASE $name", java.util.Map.of("name", "NORMALIZED"))
                    .consume();
            f.grant("SET DATABASE ACCESS ON DBMS");
            // The runtime's own parameter names are reserved: a client cannot supply or override one.
            var reserved = assertThrows(ClientException.class, () -> system.run(
                            "ALTER DATABASE $name SET ACCESS READ ONLY",
                            java.util.Map.of("name", "NORMALIZED", "__internal_databaseAccess", "READ_WRITE"))
                    .consume());
            assertTrue(reserved.getMessage().contains("illegal name"), reserved.getMessage());
            assertEquals(
                    "read-write",
                    f.system
                            .run("SHOW DATABASE normalized YIELD access RETURN access")
                            .single()
                            .get(0)
                            .asString());
            system.run("ALTER DATABASE $name SET ACCESS READ ONLY", java.util.Map.of("name", "NORMALIZED"))
                    .consume();
            assertEquals(
                    "read-only",
                    f.system
                            .run("SHOW DATABASE normalized YIELD access RETURN access")
                            .single()
                            .get(0)
                            .asString());
        }
    }

    private static void denied(Session session, String command) {
        var error =
                assertThrows(ClientException.class, () -> session.run(command).consume(), command);
        assertEquals("Neo.ClientError.Security.Forbidden", error.code(), command + ": " + error.getMessage());
    }

    /** Scope checks use targets admitted under the current policy, so every policy change takes fresh ones. */
    private static final class CurrentTransactionTargets implements AutoCloseable {
        private final org.neo4j.driver.Session ownSession;
        private final org.neo4j.driver.Session otherSession;
        org.neo4j.driver.Transaction own;
        org.neo4j.driver.Transaction other;
        String ownId;
        String otherId;

        CurrentTransactionTargets(org.neo4j.driver.Session ownSession, org.neo4j.driver.Session otherSession) {
            this.ownSession = ownSession;
            this.otherSession = otherSession;
            refresh();
        }

        void refresh() {
            close();
            own = ownSession.beginTransaction();
            other = otherSession.beginTransaction();
            ownId = own.run(
                            "SHOW TRANSACTIONS YIELD transactionId, username WHERE username = 'worker' RETURN transactionId")
                    .single()
                    .get(0)
                    .asString();
            otherId = other.run("SHOW TRANSACTIONS YIELD transactionId, username, database "
                            + "WHERE username = 'neo4j' AND database = 'neo4j' RETURN transactionId")
                    .single()
                    .get(0)
                    .asString();
        }

        @Override
        public void close() {
            try {
                if (other != null) other.close();
            } finally {
                if (own != null) own.close();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;
        final Session system;

        Fixture() {
            this(false);
        }

        Fixture(boolean blocked) {
            server = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .withConfig(
                            org.neo4j.configuration.GraphDatabaseInternalSettings.block_create_drop_database, blocked)
                    .withConfig(
                            org.neo4j.configuration.GraphDatabaseInternalSettings.block_start_stop_database, blocked)
                    .withConfig(org.neo4j.configuration.GraphDatabaseInternalSettings.block_alter_database, blocked)
                    .build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
                initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
            system = admin.session(SessionConfig.forDatabase("system"));
            system.run("CREATE ROLE scoped").consume();
            system.run("CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                    .consume();
            system.run("GRANT ROLE scoped TO worker").consume();
        }

        void grant(String privilege) {
            system.run("GRANT " + privilege + " TO scoped").consume();
        }

        Driver user(String name) {
            return GraphDatabase.driver(server.boltURI(), AuthTokens.basic(name, "worker-password-123"));
        }

        @Override
        public void close() {
            system.close();
            admin.close();
            server.close();
        }
    }
}
