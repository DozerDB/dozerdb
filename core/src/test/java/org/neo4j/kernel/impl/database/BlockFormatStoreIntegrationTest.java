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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.archive.Loader;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.io.fs.DefaultFileSystemAbstraction;
import org.neo4j.io.layout.Neo4jLayout;

/**
 * From Neo4j 2026.11.0, {@code db.format} defaults to {@code block} and Community ships the block storage engine, so
 * a database DozerDB creates is a block store, while a store an earlier release created ({@code aligned}, the only
 * format Community could write before) keeps its format. One server then holds both. Authenticated Bolt drivers
 * make every observation against a real server on a directory that outlives it; the format is the {@code store}
 * column of {@code SHOW DATABASES}, and a dump is checked by loading it, as {@code neo4j-admin database load} does,
 * into the files of a new database the server then creates and serves.
 */
class BlockFormatStoreIntegrationTest {
    private static final String PASSWORD = "block-format-password-123";

    @TempDir
    Path directory;

    @Test
    void aNewDatabaseIsBlockAndItsDropDumpLoadsAsABlockDatabase() throws Exception {
        Path home = directory.resolve("home");
        try (var server = new Server(home, true, null)) {
            assertTrue(server.store("neo4j").startsWith("block-"), server.store("neo4j"));
            server.createWithMarker("victim");
            assertTrue(server.store("victim").startsWith("block-"), server.store("victim"));

            server.run("system", "DROP DATABASE victim DUMP DATA");

            assertFalse(server.listed("victim"), "the drop committed");
            List<Path> dumps = dumps(home, "victim");
            assertEquals(1, dumps.size(), "the block database was deleted and no dump of it was written");
            assertEquals(1, server.restored(home, dumps.get(0), "restored"), "the dump lost the block data");
            assertTrue(server.store("restored").startsWith("block-"), server.store("restored"));
        }
    }

    @Test
    void anAlignedStoreKeepsItsFormatBesideANewBlockDatabaseOnOneServer() throws Exception {
        Path home = directory.resolve("home");
        // An earlier release could only create aligned stores; the setting reproduces such a store here.
        try (var earlier = new Server(home, true, "aligned")) {
            earlier.createWithMarker("earlier");
            assertTrue(earlier.store("earlier").contains("aligned"), earlier.store("earlier"));
        }
        try (var server = new Server(home, false, null)) {
            assertTrue(
                    server.store("earlier").contains("aligned"),
                    "the restart changed the format: " + server.store("earlier"));
            assertTrue(server.store("neo4j").contains("aligned"), server.store("neo4j"));
            server.createWithMarker("later");
            assertTrue(server.store("later").startsWith("block-"), server.store("later"));

            // Both serve reads and writes side by side.
            server.run("earlier", "CREATE (:Kept)");
            server.run("later", "CREATE (:Kept)");
            assertEquals(2, server.kept("earlier"));
            assertEquals(2, server.kept("later"));

            // The aligned store's drop dump loads as the aligned store it was.
            server.run("system", "DROP DATABASE earlier DUMP DATA");
            List<Path> dumps = dumps(home, "earlier");
            assertEquals(1, dumps.size(), "the aligned database was deleted and no dump of it was written");
            assertEquals(2, server.restored(home, dumps.get(0), "restored"), "the dump lost the aligned data");
            assertTrue(server.store("restored").contains("aligned"), server.store("restored"));
            assertEquals(2, server.kept("later"), "the block database lost its data");
        }
    }

    /** The dumps of the database's drops: {@code <dumps root>/<name>-<time>-<id>/<name>.dump}. */
    private static List<Path> dumps(Path home, String database) throws IOException {
        Path root = home.resolve("data").resolve("dumps");
        if (!Files.isDirectory(root)) return List.of();
        try (var entries = Files.list(root)) {
            return entries.filter(entry -> entry.getFileName().toString().startsWith(database + "-"))
                    .map(entry -> entry.resolve(database + ".dump"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList();
        }
    }

    /** One run of the server on the shared home directory, with an authenticated administrator. */
    private static final class Server implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;

        Server(Path home, boolean first, String format) {
            var builder = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    // The harness removes only its own directory at close; this one outlives the server.
                    .withConfig(GraphDatabaseSettings.neo4j_home, home)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true);
            if (format != null) builder.withConfig(GraphDatabaseSettings.db_format, format);
            server = builder.build();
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

        void run(String database, String query) {
            try (var session = admin.session(SessionConfig.forDatabase(database))) {
                session.run(query).consume();
            }
        }

        void createWithMarker(String database) {
            run("system", "CREATE DATABASE " + database);
            awaitOnline(database);
            run(database, "CREATE (:Kept)");
        }

        /** Loads the dump into the files of a new database, has the server create it, and counts its markers. */
        long restored(Path home, Path dump, String name) throws Exception {
            try (var fileSystem = new DefaultFileSystemAbstraction()) {
                new Loader(fileSystem).load(Neo4jLayout.of(home).databaseLayout(name), dump);
            }
            run("system", "CREATE DATABASE " + name);
            awaitOnline(name);
            return kept(name);
        }

        /** Waits for the database to be online, since DozerDB does not support WAIT on database commands. */
        void awaitOnline(String database) {
            WaitLimit.until(database + " is online", () -> "online".equals(status(database)), () -> status(database));
        }

        String status(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                var rows = session.run(
                                "SHOW DATABASES YIELD name, currentStatus WHERE name = $name RETURN currentStatus",
                                Map.of("name", database))
                        .list();
                return rows.isEmpty() ? "absent" : rows.get(0).get(0).asString();
            }
        }

        long kept(String database) {
            try (var session = admin.session(SessionConfig.forDatabase(database))) {
                return session.run("MATCH (n:Kept) RETURN count(n) AS n")
                        .single()
                        .get("n")
                        .asLong();
            }
        }

        boolean listed(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                return session.run("SHOW DATABASES YIELD name RETURN collect(name) AS names")
                        .single()
                        .get("names")
                        .asList()
                        .contains(database);
            }
        }

        /** The store format and version {@code SHOW DATABASES} reports, for example {@code block-block-1.1}. */
        String store(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                return session.run(
                                "SHOW DATABASES YIELD name, store WHERE name = $name RETURN store",
                                Map.of("name", database))
                        .single()
                        .get("store")
                        .asString();
            }
        }

        @Override
        public void close() {
            admin.close();
            server.close();
        }
    }
}
