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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.database.DatabaseStoreInstrumentation;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.Label;

/**
 * A dropped database's files are never served under its name again. Authenticated Bolt drivers issue every
 * command and make every observation, against a real server that is stopped and started again on the same
 * directory. The interruption is a store deletion or a database lookup that fails where the server makes it
 * ({@link DatabaseStoreInstrumentation}): a drop whose deletion did not run leaves on disk exactly what a server
 * that stopped right after the commit leaves.
 */
class DroppedStoreIntegrationTest {
    private static final String PASSWORD = "administration-password-123";

    @TempDir
    Path directory;

    private Path home;
    private SecurityLogFile log;
    private final Faults faults = new Faults();

    @BeforeEach
    void prepare() throws IOException {
        home = directory.resolve("home");
        log = SecurityLogFile.in(directory.resolve("logs"));
    }

    @Test
    void aDropInterruptedBeforeItsFilesAreDeletedIsCompletedAtTheNextStart() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.deletion = Deletion.FAILS_ONCE;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));
            assertFalse(server.listed("victim"), "the drop committed");
            assertTrue(Files.exists(store("victim")), "the interrupted drop left the store on disk");
        }
        try (var server = start(false)) {
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")), "the dropped store survived the restart");
            assertFalse(Files.exists(transactionLogs("victim")), "the dropped transaction logs survived the restart");
            log.await("[local-recovery", "action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");

            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
        }
    }

    @Test
    void aDropWhoseDeletionFailedIsCompletedBeforeItsNameIsReused() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.deletion = Deletion.FAILS_ONCE;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));
            assertFalse(server.listed("victim"), "the drop committed");

            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
            log.await("[local-recovery", "action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");

            run(server.admin, "victim", "CREATE (:Kept)");
        }
        // The completed drop is not repeated: the new database keeps its data over a restart.
        try (var server = start(false)) {
            assertEquals(1, server.kept("victim"));
        }
    }

    @Test
    void aReplacementInterruptedBeforeTheOldFilesAreDeletedStartsEmpty() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.deletion = Deletion.FAILS_ONCE;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE OR REPLACE DATABASE victim"));
            assertTrue(server.listed("victim"), "the replacement committed");
            assertTrue(Files.exists(store("victim")), "the interrupted replacement left the old store on disk");
        }
        try (var server = start(false)) {
            assertTrue(server.listed("victim"));
            log.await("[local-recovery", "action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");
            assertEquals(0, server.kept("victim"), "the replacement serves the replaced data");
            run(server.admin, "victim", "CREATE (:Kept)");
        }
        try (var server = start(false)) {
            assertEquals(1, server.kept("victim"), "the replacement lost its own data at a later start");
        }
    }

    @Test
    void aStoreThatCannotBeDeletedKeepsItsNameClosed() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.deletion = Deletion.FAILS;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));
            assertFalse(server.listed("victim"), "the drop committed");

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"), "a database was created over a store that could not be deleted");
            log.await("[local-recovery", "action=DROPPED_STORE_DELETION", "resource=victim", "outcome=FAILED");
        }
        try (var server = start(false)) {
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"));

            // Once the store can be deleted, the name is free again and the database is empty.
            faults.deletion = Deletion.WORKS;
            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
        }
    }

    @Test
    void aReplacementWhoseOldStoreCannotBeDeletedIsNotStarted() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.deletion = Deletion.FAILS;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE OR REPLACE DATABASE victim"));
        }
        try (var server = start(false)) {
            assertTrue(server.listed("victim"));
            assertThrows(Neo4jException.class, () -> server.kept("victim"), "the replacement serves the old store");
            log.await("[local-recovery", "action=DROPPED_STORE_OPEN", "resource=victim", "outcome=REFUSED");
        }
        faults.deletion = Deletion.WORKS;
        try (var server = start(false)) {
            assertEquals(0, server.kept("victim"), "the replacement serves the replaced data");
        }
    }

    @Test
    void aDatabaseLookupThatFailsFailsTheStopAndTheDrop() throws Exception {
        try (var server = start(true)) {
            server.createVictim();

            faults.lookupFails = true;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "STOP DATABASE victim"));
            faults.lookupFails = false;
            assertEquals("online", server.status("victim"), "a stop that resolved no database committed");
            assertEquals(1, server.kept("victim"));

            faults.lookupFails = true;
            assertThrows(
                    Neo4jException.class,
                    () -> run(server.admin, "system", "DROP DATABASE victim"),
                    "a drop that resolved no database committed");
            faults.lookupFails = false;
            assertTrue(server.listed("victim"), "a drop that resolved no database committed");
            assertEquals(1, server.kept("victim"));

            run(server.admin, "system", "DROP DATABASE victim");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")));
        }
    }

    @Test
    void theDefaultDatabaseIsNeitherDroppedNorReplaced() throws Exception {
        try (var server = start(true)) {
            run(server.admin, "neo4j", "CREATE (:Kept)");

            var drop = assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE neo4j"));
            assertTrue(drop.getMessage().contains("default database"), drop.getMessage());
            var replace = assertThrows(
                    Neo4jException.class, () -> run(server.admin, "system", "CREATE OR REPLACE DATABASE neo4j"));
            assertTrue(replace.getMessage().contains("default database"), replace.getMessage());

            assertTrue(server.listed("neo4j"));
            assertEquals("online", server.status("neo4j"));
            assertEquals(1, server.kept("neo4j"));
        }
        try (var server = start(false)) {
            assertEquals(1, server.kept("neo4j"));
        }
    }

    /**
     * An installation of an earlier release: its drops left records that say nothing about their files, and a
     * database created under such a name since then is live. The upgrade must open it as before.
     */
    @Test
    void aDatabaseRecreatedUnderANameAnEarlierReleaseDroppedKeepsItsStore() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            var system = server.server.databaseManagementService().database("system");
            // Written in two steps, so that the running server does not take the record for a drop of its own.
            String record;
            try (var transaction = system.beginTx()) {
                var node = transaction.createNode();
                node.setProperty("name", "victim");
                node.setProperty("timestamp", System.currentTimeMillis());
                record = node.getElementId();
                transaction.commit();
            }
            try (var transaction = system.beginTx()) {
                transaction.getNodeByElementId(record).addLabel(Label.label("DeletedDatabase"));
                transaction.commit();
            }
            assertEquals(1, server.kept("victim"));
        }
        try (var server = start(false)) {
            assertEquals(1, server.kept("victim"), "an upgrade deleted or refused a live database's store");
            assertTrue(log.matching("action=DROPPED_STORE").isEmpty(), log.text());
        }
    }

    /**
     * A database created under the name of one that was dropped: the completed drop has nothing left to delete, so
     * a restart, which looks for drops whose files are still pending, leaves the new store and its data alone.
     */
    @Test
    void aDatabaseRecreatedAfterADropKeepsItsStoreOverARestart() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "DROP DATABASE victim");
            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
            run(server.admin, "victim", "CREATE (:Kept)");
            run(server.admin, "victim", "CREATE (:Kept)");
        }
        try (var server = start(false)) {
            assertEquals(2, server.kept("victim"), "a restart lost the data of the re-created database");
            assertTrue(Files.exists(store("victim")), "a restart deleted the re-created store");
            assertTrue(Files.exists(transactionLogs("victim")), "a restart deleted the re-created transaction logs");
        }
    }

    /**
     * A DROP DATABASE IF EXISTS that lost to another drop, held open while the name is asked for again, and
     * committed: it ordered no deletion of files. The database created after it keeps its store and its data
     * over a restart, where a second order for the name would have been carried out.
     */
    @Test
    void aLostDropLeavesNoDeletionForTheDatabaseCreatedAfterIt() throws Exception {
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var server = start(true);
                var session = server.admin.session(SessionConfig.forDatabase("system"))) {
            server.createVictim();
            var lost = session.beginTransaction();
            try (var winner = server.admin.session(SessionConfig.forDatabase("system"));
                    var open = winner.beginTransaction()) {
                open.run("DROP DATABASE victim").consume();
                var waiting = pool.submit(
                        () -> lost.run("DROP DATABASE victim IF EXISTS").consume());
                assertWaits(waiting, "DROP DATABASE victim IF EXISTS");
                open.commit();
                waiting.get(org.dozerdb.test.WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            }
            var created = pool.submit(() -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertWaits(created, "CREATE DATABASE victim");
            lost.commit();
            created.get(org.dozerdb.test.WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            run(server.admin, "victim", "CREATE (:Kept)");
            run(server.admin, "victim", "CREATE (:Kept)");
            try (var transaction =
                    server.server.databaseManagementService().database("system").beginTx()) {
                assertEquals(
                        1,
                        transaction.findNodes(Label.label("DeletedDatabase"), "name", "victim").stream()
                                .count(),
                        "records of a drop of victim");
            }
        } finally {
            pool.shutdownNow();
        }
        try (var server = start(false)) {
            assertEquals(2, server.kept("victim"), "a restart lost the data of the re-created database");
            assertTrue(Files.exists(store("victim")), "a restart deleted the re-created store");
            assertTrue(Files.exists(transactionLogs("victim")), "a restart deleted the re-created transaction logs");
        }
    }

    /**
     * DROP DATABASE IF EXISTS and CREATE DATABASE of a name, both issued while a transaction that drops the database
     * is open, as clients issue them: each waits, and they then run one after the other in either order. Either the
     * drop found nothing and the new database stays, with its data and files, over a restart; or the drop came
     * second and removed the new database as any drop does. In no order does a drop that removed nothing take the
     * new database's files.
     */
    @Test
    void aDropAndACreateQueuedBehindADropLeaveTheNameConsistent() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        boolean kept;
        try (var server = start(true)) {
            server.createVictim();
            java.util.concurrent.Future<?> drop;
            java.util.concurrent.Future<?> create;
            try (var winner = server.admin.session(SessionConfig.forDatabase("system"));
                    var open = winner.beginTransaction()) {
                open.run("DROP DATABASE victim").consume();
                drop = pool.submit(() -> run(server.admin, "system", "DROP DATABASE victim IF EXISTS"));
                assertWaits(drop, "DROP DATABASE victim IF EXISTS");
                create = pool.submit(() -> run(server.admin, "system", "CREATE DATABASE victim"));
                assertWaits(create, "CREATE DATABASE victim");
                open.commit();
            }
            drop.get(org.dozerdb.test.WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            create.get(org.dozerdb.test.WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            kept = server.listed("victim");
            long records;
            try (var transaction =
                    server.server.databaseManagementService().database("system").beginTx()) {
                records = transaction.findNodes(Label.label("DeletedDatabase"), "name", "victim").stream()
                        .count();
            }
            assertEquals(kept ? 1 : 2, records, "records of a drop of victim; the name is listed = " + kept);
            if (kept) {
                assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
                run(server.admin, "victim", "CREATE (:Kept)");
                run(server.admin, "victim", "CREATE (:Kept)");
            }
        } finally {
            pool.shutdownNow();
        }
        try (var server = start(false)) {
            assertEquals(kept, server.listed("victim"), "a restart changed whether the name is listed");
            if (kept) {
                assertEquals(2, server.kept("victim"), "a restart lost the data of the re-created database");
                assertTrue(Files.exists(store("victim")), "a restart deleted the re-created store");
            } else {
                assertFalse(Files.exists(store("victim")), "the store of the dropped database is still there");
            }
        }
    }

    /** Requires that the command is still running after the window in which it would have finished unhindered. */
    private static void assertWaits(java.util.concurrent.Future<?> command, String what) throws Exception {
        try {
            // Not a wait limit: the window in which the command must not finish, as it has to wait for an open
            // transaction; long enough for it to reach that wait.
            Object early = command.get(2, java.util.concurrent.TimeUnit.SECONDS);
            throw new AssertionError(what + " did not wait for the open transaction: " + early);
        } catch (java.util.concurrent.TimeoutException waiting) {
            // expected
        }
    }

    private Path store(String database) {
        return home.resolve("data").resolve("databases").resolve(database);
    }

    private Path transactionLogs(String database) {
        return home.resolve("data").resolve("transactions").resolve(database);
    }

    private Server start(boolean first) {
        return new Server(home, log, faults, first);
    }

    private static void run(Driver driver, String database, String query) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query).consume();
        }
    }

    private enum Deletion {
        WORKS,
        FAILS_ONCE,
        FAILS
    }

    /** Fails the victim's store deletion or every database lookup while the test asks for it. */
    private static final class Faults implements DatabaseStoreInstrumentation {
        volatile Deletion deletion = Deletion.WORKS;
        volatile boolean lookupFails;

        @Override
        public void resolvingDatabases() {
            if (lookupFails) throw new IllegalStateException("database lookup failed by the test");
        }

        @Override
        public synchronized void deletingStore(String databaseName) {
            if (!databaseName.equals("victim") || deletion == Deletion.WORKS) return;
            if (deletion == Deletion.FAILS_ONCE) deletion = Deletion.WORKS;
            throw new UncheckedIOException(new IOException("store deletion skipped by the test"));
        }
    }

    /** One run of the server on the shared home directory, with an authenticated administrator. */
    private static final class Server implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;

        Server(Path home, SecurityLogFile log, DatabaseStoreInstrumentation instrumentation, boolean first) {
            server = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
                @Override
                protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                        org.neo4j.configuration.Config config,
                        org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                    var extra = dependencies.dependencies() == null
                            ? new org.neo4j.collection.Dependencies()
                            : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                    extra.satisfyDependency(instrumentation);
                    return super.createNeo(
                            config,
                            org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                    .dependencies(extra));
                }
            }.withDisabledServer()
                    // The harness removes only its own directory at close; this one outlives the server.
                    .withConfig(GraphDatabaseSettings.neo4j_home, home)
                    .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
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

        void createVictim() {
            run(admin, "system", "CREATE DATABASE victim");
            run(admin, "victim", "CREATE (:Kept)");
        }

        /** The number of marker nodes in the database: answers only while the database runs on its own store. */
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

        String status(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                return session.run(
                                "SHOW DATABASES YIELD name, requestedStatus WHERE name = $name RETURN requestedStatus",
                                Map.of("name", database))
                        .single()
                        .get("requestedStatus")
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
