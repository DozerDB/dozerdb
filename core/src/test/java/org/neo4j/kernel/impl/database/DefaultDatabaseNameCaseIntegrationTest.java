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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * A server whose default database name is configured in mixed case ({@code Movies}) runs one default database,
 * under the normalised name ({@code movies}) that the system database holds. Authenticated Bolt drivers issue
 * every command and make every observation, against a real server that is stopped and started again on the same
 * directory.
 */
class DefaultDatabaseNameCaseIntegrationTest {
    private static final String CONFIGURED = "Movies";
    private static final String NORMALISED = "movies";
    private static final String PASSWORD = "administration-password-123";
    private static final String READER_PASSWORD = "reader-password-123";

    @TempDir
    Path directory;

    private Path home;

    @BeforeEach
    void prepare() {
        home = directory.resolve("home");
    }

    @Test
    void theDefaultDatabaseStartsServesIsListedOnceAndComesBackAfterARestart() {
        try (var server = start(true)) {
            run(server.admin, NORMALISED, "CREATE (:Kept)");

            assertEquals(1, server.kept(NORMALISED));
            assertEquals(1, server.kept(CONFIGURED), "the name as configured does not reach the default database");
            assertEquals(1, server.keptAtHome(server.admin), "a session that names no database is not served");
            server.assertListedOnceAsDefault();
            assertEquals(List.of(NORMALISED), server.names(server.admin, "SHOW DEFAULT DATABASE"));
            assertEquals(List.of(NORMALISED), server.names(server.admin, "SHOW HOME DATABASE"));
            assertTrue(Files.isDirectory(store(NORMALISED)), "the default database's store is not under its name");
        }
        try (var server = start(false)) {
            assertEquals(1, server.kept(NORMALISED), "the default database lost its data over a restart");
            assertEquals(1, server.keptAtHome(server.admin));
            server.assertListedOnceAsDefault();
        }
    }

    @Test
    void theDefaultDatabaseIsNeitherDroppedNorReplacedUnderEitherSpelling() {
        try (var server = start(true)) {
            run(server.admin, NORMALISED, "CREATE (:Kept)");

            for (String name : List.of(NORMALISED, CONFIGURED)) {
                for (String command : List.of("DROP DATABASE " + name, "CREATE OR REPLACE DATABASE " + name)) {
                    var refused =
                            assertThrows(Neo4jException.class, () -> run(server.admin, "system", command), command);
                    assertTrue(refused.getMessage().contains("default database"), refused.getMessage());
                }
            }

            server.assertListedOnceAsDefault();
            assertEquals(1, server.kept(NORMALISED));
        }
        try (var server = start(false)) {
            server.assertListedOnceAsDefault();
            assertEquals(1, server.kept(NORMALISED));
        }
    }

    @Test
    void otherDatabasesAreCreatedServedAndDroppedBesideTheDefaultDatabase() {
        try (var server = start(true)) {
            run(server.admin, NORMALISED, "CREATE (:Kept)");
            run(server.admin, "system", "CREATE DATABASE Other");
            run(server.admin, "other", "CREATE (:Kept), (:Kept)");
            run(server.admin, "system", "CREATE DATABASE passing");
            run(server.admin, "system", "DROP DATABASE passing");

            assertEquals(2, server.kept("other"));
            assertEquals(1, server.kept(NORMALISED), "another database's data reached the default database");
            assertEquals(List.of(NORMALISED, "other", "system"), server.names(server.admin, "SHOW DATABASES"));
            assertFalse(Files.exists(store("passing")), "a dropped database's store remains");
        }
        try (var server = start(false)) {
            assertEquals(List.of(NORMALISED, "other", "system"), server.names(server.admin, "SHOW DATABASES"));
            assertEquals(2, server.kept("other"));
            assertEquals(1, server.kept(NORMALISED));
            server.assertListedOnceAsDefault();

            run(server.admin, "system", "CREATE OR REPLACE DATABASE other");
            assertEquals(0, server.kept("other"), "the replacement serves the replaced data");
            run(server.admin, "system", "DROP DATABASE other");
            assertEquals(List.of(NORMALISED, "system"), server.names(server.admin, "SHOW DATABASES"));
            assertFalse(Files.exists(store("other")), "a dropped database's store remains");
            assertEquals(1, server.kept(NORMALISED));
        }
    }

    /**
     * A user without a home database of its own has the default database as its home: the built-in access to the
     * home database and a grant on the home graph apply there, and nowhere else.
     */
    @Test
    void aUserWithoutAHomeDatabaseOfItsOwnHasTheDefaultDatabaseAsItsHome() {
        try (var server = start(true)) {
            run(server.admin, NORMALISED, "CREATE (:Kept)");
            run(server.admin, "system", "CREATE DATABASE other");
            run(server.admin, "other", "CREATE (:Kept)");
            run(
                    server.admin,
                    "system",
                    "CREATE USER reader SET PASSWORD '" + READER_PASSWORD + "' CHANGE NOT REQUIRED");
            run(server.admin, "system", "CREATE ROLE homereader");
            run(server.admin, "system", "GRANT MATCH {*} ON HOME GRAPH NODES * TO homereader");
            run(server.admin, "system", "GRANT ROLE homereader TO reader");

            server.assertReaderIsAtHomeInTheDefaultDatabaseOnly();
        }
        try (var server = start(false)) {
            server.assertReaderIsAtHomeInTheDefaultDatabaseOnly();
        }
    }

    /** A denial on the home graph applies in the default database for a user without a home of its own. */
    @Test
    void aDenialOnTheHomeGraphAppliesInTheDefaultDatabaseOnly() {
        try (var server = start(true)) {
            run(server.admin, NORMALISED, "CREATE (:Kept)");
            run(server.admin, "system", "CREATE DATABASE other");
            run(server.admin, "other", "CREATE (:Kept)");
            run(
                    server.admin,
                    "system",
                    "CREATE USER reader SET PASSWORD '" + READER_PASSWORD + "' CHANGE NOT REQUIRED");
            run(server.admin, "system", "CREATE ROLE awayreader");
            run(server.admin, "system", "GRANT ACCESS ON DATABASE * TO awayreader");
            run(server.admin, "system", "GRANT MATCH {*} ON GRAPH * NODES * TO awayreader");
            run(server.admin, "system", "DENY MATCH {*} ON HOME GRAPH NODES * TO awayreader");
            run(server.admin, "system", "GRANT ROLE awayreader TO reader");

            try (var reader =
                    GraphDatabase.driver(server.server.boltURI(), AuthTokens.basic("reader", READER_PASSWORD))) {
                assertEquals(0, server.keptAtHome(reader), "the home denial does not apply in the default database");
                try (var session = reader.session(SessionConfig.forDatabase(CONFIGURED))) {
                    assertEquals(0, kept(session), "the home denial does not apply under the configured name");
                }
                try (var session = reader.session(SessionConfig.forDatabase("other"))) {
                    assertEquals(1, kept(session), "the home denial applies in a database that is not the home");
                }
            }
        }
    }

    /** Without authentication every session that names no database is given the default database, as its home. */
    @Test
    void withoutAuthenticationTheDefaultDatabaseIsEverySessionsHome() {
        try (var server = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.neo4j_home, home)
                        .withConfig(GraphDatabaseSettings.initial_default_database, CONFIGURED)
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .build();
                var client = GraphDatabase.driver(server.boltURI(), AuthTokens.none())) {
            run(client, NORMALISED, "CREATE (:Kept)");
            try (var session = client.session()) {
                var result = session.run("MATCH (n:Kept) RETURN count(n) AS n");
                assertEquals(1, result.single().get("n").asLong());
                assertEquals(NORMALISED, result.consume().database().name());
            }
            try (var session = client.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        List.of(NORMALISED),
                        session.run("SHOW HOME DATABASE YIELD name")
                                .list(row -> row.get("name").asString()));
            }
        }
    }

    private Path store(String database) {
        return home.resolve("data").resolve("databases").resolve(database);
    }

    private Server start(boolean first) {
        return new Server(home, first);
    }

    private static void run(Driver driver, String database, String query) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query).consume();
        }
    }

    private static long kept(Session session) {
        return session.run("MATCH (n:Kept) RETURN count(n) AS n")
                .single()
                .get("n")
                .asLong();
    }

    /** One run of the server on the shared home directory, with an authenticated administrator. */
    private static final class Server implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;

        Server(Path home, boolean first) {
            server = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder()
                    .withDisabledServer()
                    // The harness removes only its own directory at close; this one outlives the server.
                    .withConfig(GraphDatabaseSettings.neo4j_home, home)
                    .withConfig(GraphDatabaseSettings.initial_default_database, CONFIGURED)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .build();
            if (first) {
                try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                        var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                    system.run(
                                    "ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password",
                                    Map.of("password", PASSWORD))
                            .consume();
                } catch (RuntimeException | Error failure) {
                    server.close();
                    throw failure;
                }
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
        }

        /** The number of marker nodes in the database: answers only while the database runs on its own store. */
        long kept(String database) {
            try (var session = admin.session(SessionConfig.forDatabase(database))) {
                return DefaultDatabaseNameCaseIntegrationTest.kept(session);
            }
        }

        /** The number of marker nodes in the database a session that names none is given. */
        long keptAtHome(Driver driver) {
            try (var session = driver.session()) {
                return DefaultDatabaseNameCaseIntegrationTest.kept(session);
            }
        }

        /** The database names a command lists, in name order. */
        List<String> names(Driver driver, String command) {
            try (var session = driver.session(SessionConfig.forDatabase("system"))) {
                return session.run(command + " YIELD name RETURN name ORDER BY name")
                        .list(row -> row.get("name").asString());
            }
        }

        void assertListedOnceAsDefault() {
            final List<Record> rows;
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                rows = session.run(
                                "SHOW DATABASES YIELD name, default, home, currentStatus, requestedStatus"
                                        + " WHERE toLower(name) = $name"
                                        + " RETURN name, default, home, currentStatus, requestedStatus",
                                Map.of("name", NORMALISED))
                        .list();
            }
            assertEquals(1, rows.size(), "the default database is not listed exactly once: " + rows);
            var row = rows.get(0);
            assertEquals(NORMALISED, row.get("name").asString());
            assertTrue(row.get("default").asBoolean(), "not listed as the default database: " + row);
            assertTrue(row.get("home").asBoolean(), "not listed as the administrator's home database: " + row);
            assertEquals("online", row.get("requestedStatus").asString());
            assertEquals("online", row.get("currentStatus").asString());
        }

        void assertReaderIsAtHomeInTheDefaultDatabaseOnly() {
            try (var reader = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("reader", READER_PASSWORD))) {
                assertEquals(1, keptAtHome(reader), "the home grant does not apply in the default database");
                for (String name : List.of(NORMALISED, CONFIGURED)) {
                    try (var session = reader.session(SessionConfig.forDatabase(name))) {
                        assertEquals(1, DefaultDatabaseNameCaseIntegrationTest.kept(session), name);
                    }
                }
                assertEquals(List.of(NORMALISED), names(reader, "SHOW HOME DATABASE"));
                assertThrows(
                        Neo4jException.class,
                        () -> {
                            try (var session = reader.session(SessionConfig.forDatabase("other"))) {
                                DefaultDatabaseNameCaseIntegrationTest.kept(session);
                            }
                        },
                        "a database that is not the user's home was served");
            }
        }

        @Override
        public void close() {
            admin.close();
            server.close();
        }
    }
}
