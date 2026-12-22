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

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.dozerdb.security.AuthorizationLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.driver.*;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.Direction;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

class NativeCatalogIntegrationTest {
    private static final String PASSWORD = "release-password-123";

    private static Driver login(Neo4j server, String user) {
        return GraphDatabase.driver(
                server.boltURI(),
                AuthTokens.basic(user, PASSWORD),
                Config.builder().withMaxConnectionPoolSize(1).build());
    }

    private static void atHome(Driver user, String database, int expected) {
        try (var session = user.session()) {
            var result = session.run("MATCH (n:Marker) RETURN count(n)");
            assertEquals(expected, result.single().get(0).asInt());
            assertEquals(database, result.consume().database().name());
        }
    }

    private static void write(Driver admin, String database, String command) {
        try (var session = admin.session(SessionConfig.forDatabase(database))) {
            session.run(command).consume();
        }
    }

    @Test
    void missingHomeMovesTheSessionButNeverTheHomeGrant() {
        var reads = new AuthorizationConcurrencyIntegrationTest.Reads("visitor");
        try (var f = new Fixture(reads, Map.of())) {
            write(f.admin, "neo4j", "CREATE (:Marker)");
            f.system("CREATE USER visitor SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            f.system("CREATE ROLE localreader");
            f.system("GRANT ACCESS ON DATABASE neo4j TO localreader");
            f.system("GRANT MATCH {*} ON HOME GRAPH NODES Marker TO localreader");
            f.system("GRANT ROLE localreader TO visitor");
            try (var user = login(f.server, "visitor")) {
                atHome(user, "neo4j", 1);
                f.system("ALTER USER visitor SET HOME DATABASE sales");
                atHome(user, "neo4j", 0);
                assertTrue(reads.count.getAndSet(0) > 0);
                f.system("CREATE DATABASE sales");
                atHome(user, "sales", 0);
                write(f.admin, "sales", "CREATE (:Marker), (:Marker)");
                atHome(user, "sales", 2);
                f.system("DROP DATABASE sales");
                atHome(user, "neo4j", 0);
                assertEquals(0, reads.count.get(), "catalog changes need no new native policy read");
                try (var fresh = login(f.server, "visitor")) {
                    atHome(fresh, "neo4j", 0);
                }
                f.system("ALTER USER visitor REMOVE HOME DATABASE");
                atHome(user, "neo4j", 1);
                atHome(f.admin, "neo4j", 1);
            }
        }
    }

    @Test
    void namedGrantsFollowTheNameAcrossDropAndRecreationAndResolveFreshLabelTokens() {
        try (var f = new Fixture()) {
            f.system("CREATE DATABASE sales");
            f.system("CREATE USER visitor SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            f.system("CREATE ROLE localreader");
            f.system("GRANT ACCESS ON DATABASE sales TO localreader");
            f.system("GRANT MATCH {*} ON GRAPH sales NODES Marker TO localreader");
            f.system("GRANT ROLE localreader TO visitor");
            write(f.admin, "sales", "CREATE (:Marker)");
            write(f.admin, "sales", "CREATE (:Secret)");
            try (var user = login(f.server, "visitor");
                    var sales = user.session(SessionConfig.forDatabase("sales"))) {
                assertEquals(1, visible(sales));
                var refused = assertThrows(Neo4jException.class, () -> f.system("RENAME DATABASE sales TO archive"));
                assertEquals("Neo.ClientError.Statement.SyntaxError", refused.code());
                assertEquals(1, visible(sales));
                f.system("DROP DATABASE sales");
                assertThrows(Neo4jException.class, () -> visible(sales));
                f.system("CREATE DATABASE archive");
                write(f.admin, "archive", "CREATE (:Marker)");
                try (var archive = user.session(SessionConfig.forDatabase("archive"))) {
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(Neo4jException.class, () -> visible(archive))
                                    .code());
                }
                f.system("CREATE DATABASE sales");
                assertEquals(0, visible(sales));
                // Reverse token allocation so reuse of the old Marker token would expose Secret.
                write(f.admin, "sales", "CREATE (:Secret)");
                write(f.admin, "sales", "CREATE (:Marker), (:Marker)");
                assertEquals(2, visible(sales));
                try (var fresh = login(f.server, "visitor");
                        var next = fresh.session(SessionConfig.forDatabase("sales"))) {
                    assertEquals(2, visible(next));
                }
                try (var control = f.admin.session(SessionConfig.forDatabase("sales"))) {
                    assertEquals(3, visible(control));
                }
            }
        }
    }

    private static int visible(Session graph) {
        return graph.run("MATCH (n) RETURN count(n)").single().get(0).asInt();
    }

    @Test
    void liveReadOnlySettingsRestrictWarmWritersUntilTheRestrictionIsRemoved() {
        var reads = new AuthorizationConcurrencyIntegrationTest.Reads("writer");
        try (var f = new Fixture(reads, Map.of())) {
            f.system("CREATE DATABASE sales");
            f.system("CREATE USER writer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            f.system("GRANT ROLE publisher TO writer");
            var graph = (GraphDatabaseAPI) f.server.defaultDatabaseService();
            var config = graph.getDependencyResolver().resolveDependency(org.neo4j.configuration.Config.class);
            try (var writer = login(f.server, "writer");
                    var sales = writer.session(SessionConfig.forDatabase("sales"))) {
                sales.run("CREATE (:Marker)").consume();
                assertTrue(reads.count.getAndSet(0) > 0);
                config.setDynamic(GraphDatabaseSettings.read_only_databases, Set.of("sales"), "test");
                readOnly(sales);
                assertEquals(0, reads.count.get());
                write(writer, "neo4j", "CREATE (:Marker)");
                try (var fresh = login(f.server, "writer");
                        var next = fresh.session(SessionConfig.forDatabase("sales"))) {
                    readOnly(next);
                }
                config.setDynamic(GraphDatabaseSettings.read_only_databases, Set.of(), "test");
                sales.run("CREATE (:Marker)").consume();
                config.setDynamic(GraphDatabaseSettings.read_only_database_default, true, "test");
                readOnly(sales);
                config.setDynamic(GraphDatabaseSettings.writable_databases, Set.of("sales"), "test");
                sales.run("CREATE (:Marker)").consume();
                assertEquals(3, visible(sales));
            }
        }
    }

    private static void readOnly(Session session) {
        var failure = assertThrows(
                Neo4jException.class, () -> session.run("CREATE (:Marker)").consume());
        assertEquals("Neo.ClientError.General.WriteOnReadOnlyAccessDatabase", failure.code());
    }

    @Test
    void restartUsesTheNewDefaultAndOfflineRoleAssignments(@TempDir Path data) {
        try (var f = new Fixture(AuthorizationLifecycle.NONE, Map.of(GraphDatabaseSettings.data_directory, data))) {
            f.system("CREATE DATABASE sales");
            write(f.admin, "neo4j", "CREATE (:Marker)");
            write(f.admin, "sales", "CREATE (:Marker), (:Marker)");
            f.system("CREATE ROLE localreader");
            f.system("GRANT MATCH {*} ON HOME GRAPH NODES Marker TO localreader");
            for (String name : Set.of("visitor", "former", "incoming")) {
                f.system("CREATE USER " + name + " SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED");
            }
            f.system("GRANT ROLE localreader TO visitor");
            f.system("GRANT ROLE localreader TO former");
            try (var visitor = login(f.server, "visitor");
                    var former = login(f.server, "former");
                    var incoming = login(f.server, "incoming")) {
                atHome(visitor, "neo4j", 1);
                atHome(former, "neo4j", 1);
                atHome(incoming, "neo4j", 0);
            }
        }

        // Edit the store between authenticated runs, with client connectors disabled.
        try (var maintenance = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(BoltConnector.enabled, false)
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .build();
                var tx = maintenance
                        .databaseManagementService()
                        .database("system")
                        .beginTx()) {
            var former = tx.findNode(Label.label("User"), "name", "former");
            var incoming = tx.findNode(Label.label("User"), "name", "incoming");
            var membership = RelationshipType.withName("DOZER_MEMBER");
            var link = former.getSingleRelationship(membership, Direction.OUTGOING);
            incoming.createRelationshipTo(link.getEndNode(), membership);
            link.delete();
            tx.commit();
        }

        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.initial_default_database, "Sales")
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build();
                var visitor = login(server, "visitor");
                var former = login(server, "former");
                var incoming = login(server, "incoming");
                var old = visitor.session(SessionConfig.forDatabase("neo4j"))) {
            atHome(visitor, "sales", 2);
            assertEquals(
                    "Neo.ClientError.Security.Forbidden",
                    assertThrows(Neo4jException.class, () -> visible(old)).code());
            atHome(former, "sales", 0);
            atHome(incoming, "sales", 2);
        }
    }
}
