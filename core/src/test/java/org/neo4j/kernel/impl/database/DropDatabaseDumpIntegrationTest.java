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
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.archive.Loader;
import org.neo4j.dbms.database.DatabaseStoreInstrumentation;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.config.Setting;
import org.neo4j.io.fs.DefaultFileSystemAbstraction;
import org.neo4j.io.layout.Neo4jLayout;

/**
 * {@code DROP DATABASE ... DUMP DATA} never deletes a database's files before the dump it asks for is written.
 * Authenticated Bolt drivers issue every command and make every observation, against a real server on a directory
 * that outlives it. A dump is checked by loading it, as {@code neo4j-admin database load} does, into the files of
 * a new database that the server then creates and serves. The dump that fails after the commit is failed where the
 * server writes it ({@link DatabaseStoreInstrumentation}).
 */
class DropDatabaseDumpIntegrationTest {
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
    void dumpDataWritesALoadableDumpBeforeTheFilesAreDeleted() throws Exception {
        try (var server = start(true)) {
            server.createVictim();

            run(server.admin, "system", "DROP DATABASE victim DUMP DATA");

            assertFalse(server.listed("victim"), "the drop committed");
            assertFalse(Files.exists(store("victim")), "the dropped store is deleted");
            assertFalse(Files.exists(transactionLogs("victim")), "the dropped transaction logs are deleted");
            assertEquals(1, dumps("victim").size(), "the data was deleted and no dump of it was written");
            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=COMPLETED");

            assertEquals(1, server.restored(dumps("victim").get(0)), "the dump does not hold the dropped data");

            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                Path dump = dumps("victim").get(0);
                assertEquals("rw-------", permissions(dump), "the dump is readable by others than its owner");
                assertEquals("rwx------", permissions(dump.getParent()), "the drop's directory is open to others");
                assertEquals("rwx------", permissions(dumpsRoot()), "the dumps directory the server made is open");
            }
        }
    }

    @Test
    void destroyDataAndAPlainDropDeleteTheFilesAndWriteNoDump() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "DROP DATABASE victim DESTROY DATA");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")));

            server.createVictim();
            run(server.admin, "system", "DROP DATABASE victim");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")));

            run(server.admin, "system", "DROP DATABASE victim IF EXISTS DESTROY DATA");

            assertFalse(Files.exists(dumpsRoot()), "a drop without DUMP DATA wrote into the dumps directory");
            assertTrue(log.matching("action=DROPPED_STORE_DUMP").isEmpty(), log.text());
        }
    }

    @Test
    void ifExistsDumpsADatabaseThatExistsAndDoesNothingForOneThatDoesNot() throws Exception {
        try (var server = start(true)) {
            run(server.admin, "system", "DROP DATABASE victim IF EXISTS DUMP DATA");
            assertFalse(Files.exists(dumpsRoot()), "a drop of no database wrote into the dumps directory");

            server.createVictim();
            run(server.admin, "system", "DROP DATABASE victim IF EXISTS DUMP DATA");

            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")));
            assertEquals(1, dumps("victim").size(), "the data was deleted and no dump of it was written");
            assertEquals(1, server.restored(dumps("victim").get(0)));
        }
    }

    @Test
    void aStoppedDatabaseIsDumpedToo() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "STOP DATABASE victim");

            run(server.admin, "system", "DROP DATABASE victim DUMP DATA");

            assertFalse(Files.exists(store("victim")));
            assertEquals(1, dumps("victim").size(), "the data was deleted and no dump of it was written");
            assertEquals(1, server.restored(dumps("victim").get(0)));
        }
    }

    /** Each drop of a name keeps its own dump: a later one never replaces an earlier one. */
    @Test
    void everyDropOfANameKeepsItsOwnDump() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "DROP DATABASE victim DUMP DATA");
            server.createVictim();
            run(server.admin, "victim", "CREATE (:Kept)");
            run(server.admin, "system", "DROP DATABASE victim DUMP DATA");

            assertEquals(2, dumps("victim").size(), "a dump is missing or was replaced");
            // The first drop held one marker node, the second two; the order of the directories is not the drops'.
            assertEquals(
                    Set.of(1L, 2L),
                    Set.of(
                            server.restored(dumps("victim").get(0)),
                            server.restored(dumps("victim").get(1))),
                    "a dump does not hold its own drop's data");
        }
    }

    @Test
    void aDumpsDirectoryThatCannotBeUsedFailsTheDropAndKeepsTheDatabase() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            // Not a directory: nothing can be written under it.
            Files.createDirectories(dumpsRoot().getParent());
            Files.writeString(dumpsRoot(), "not a directory");

            var refused = assertThrows(
                    Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));

            assertTrue(refused.getMessage().contains("DUMP DATA"), refused.getMessage());
            assertTrue(refused.getMessage().contains("server.directories.dumps.root"), refused.getMessage());
            assertTrue(server.listed("victim"), "a drop whose dump could not be written committed");
            assertEquals("online", server.status("victim"));
            assertEquals(1, server.kept("victim"));
            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=REFUSED");
            var refusal = log.actionEvents().stream()
                    .filter(event ->
                            "DROPPED_STORE_DUMP".equals(event.get("action")) && "REFUSED".equals(event.get("outcome")))
                    .findFirst()
                    .orElseThrow();
            assertEquals("neo4j", refusal.get("executingUser"), "the refusal does not name who ran the command");

            // The same database can still be dropped without a dump.
            run(server.admin, "system", "DROP DATABASE victim DESTROY DATA");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")));
        }
    }

    @Test
    void aDumpThatFailsAfterTheCommitKeepsTheFilesUntilItIsWritten() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            faults.dumpFails = true;

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));

            assertFalse(server.listed("victim"), "the drop committed");
            assertTrue(Files.exists(store("victim")), "the files were deleted although no dump was written");
            assertTrue(dumps("victim").isEmpty());
            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=FAILED");

            // The name stays closed, and the files stay, while the dump cannot be written.
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"));
            assertTrue(Files.exists(store("victim")), "the files were deleted although no dump was written");
        }
        faults.dumpFails = false;
        try (var server = start(false)) {
            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=COMPLETED");
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");
            assertFalse(Files.exists(store("victim")), "the dropped store survived the restart");
            assertEquals(1, dumps("victim").size());
            assertEquals(1, server.restored(dumps("victim").get(0)), "the dump does not hold the dropped data");

            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
        }
    }

    /**
     * Transaction logs left behind when only the store directory was moved away are data the store needs: the
     * drop does not take them for nothing to dump, deletes nothing and keeps the name closed.
     */
    @Test
    void aStoreDirectoryMovedAwayAloneKeepsItsTransactionLogsAndTheDumpOwed() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            Path moved = directory.resolve("moved-victim");
            faults.beforeDump = () -> Files.move(store("victim"), moved);

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));
            faults.beforeDump = null;

            assertFalse(server.listed("victim"), "the drop committed");
            assertTrue(Files.exists(transactionLogs("victim")), "the transaction logs were deleted without a dump");
            assertTrue(dumps("victim").isEmpty());
            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=FAILED", "reason=DUMP_NOT_WRITTEN");

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"), "the name was opened while the dump is owed");
            assertTrue(Files.exists(transactionLogs("victim")), "the transaction logs were deleted without a dump");
        }
    }

    /** A dump that fails while it is written leaves no partial archive behind. */
    @Test
    void aDumpThatFailsWhileItIsWrittenLeavesNoPartialArchive() throws Exception {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path probe = Files.createFile(directory.resolve("probe"));
        Files.setPosixFilePermissions(probe, Set.of());
        assumeFalse(Files.isReadable(probe), "a file without permissions is readable here (root)");

        try (var server = start(true)) {
            server.createVictim();
            Path unreadable = store("victim").resolve("unreadable");
            faults.beforeDump = () -> {
                Files.writeString(unreadable, "the dump cannot read this file");
                Files.setPosixFilePermissions(unreadable, Set.of());
            };

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));
            faults.beforeDump = null;

            log.await("action=DROPPED_STORE_DUMP", "resource=victim", "outcome=FAILED", "reason=DUMP_NOT_WRITTEN");
            assertTrue(Files.exists(store("victim")), "the files were deleted although no dump was written");
            assertTrue(dumps("victim").isEmpty());
            try (var files = Files.walk(dumpsRoot())) {
                assertEquals(
                        List.of(),
                        files.filter(Files::isRegularFile).toList(),
                        "a failed dump left a file in the dumps directory");
            }
            Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("rw-------"));
        }
    }

    /** DozerDB has no composite databases and no aliases; neither form of the command loses the dump. */
    @Test
    void theCompositeAndCascadeFormsNeverDeleteWithoutADump() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            assertTrue(
                    server.droppedWithADumpOrKept("DROP COMPOSITE DATABASE victim DUMP DATA", dumps("victim")),
                    "DROP COMPOSITE DATABASE of a standard database");

            server.createVictim();
            assertTrue(
                    server.droppedWithADumpOrKept("DROP DATABASE victim CASCADE ALIASES DUMP DATA", dumps("victim")),
                    "DROP DATABASE ... CASCADE ALIASES");
        }
    }

    /** A database named by a parameter is dumped as one named in the command is. */
    @Test
    void aDatabaseNamedByAParameterIsDumpedToo() throws Exception {
        try (var server = start(true)) {
            server.createVictim();

            run(server.admin, "system", "DROP DATABASE $name DUMP DATA", Map.of("name", "victim"));

            assertFalse(server.listed("victim"), "the drop committed");
            assertFalse(Files.exists(store("victim")), "the dropped store is deleted");
            assertEquals(1, dumps("victim").size(), "the data was deleted and no dump of it was written");
            assertEquals(1, server.restored(dumps("victim").get(0)), "the dump does not hold the dropped data");
        }
    }

    /** The refusal before the commit names the database a parameter gave and tells the user why. */
    @Test
    void aDatabaseNamedByAParameterIsRefusedByNameWhileTheDumpsDirectoryCannotBeUsed() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            Files.createDirectories(dumpsRoot().getParent());
            Files.writeString(dumpsRoot(), "not a directory");

            var refused = assertThrows(
                    Neo4jException.class,
                    () -> run(server.admin, "system", "DROP DATABASE $name DUMP DATA", Map.of("name", "victim")));

            String message = refused.getMessage();
            assertTrue(message.contains("Failed to delete the specified database 'victim'"), message);
            assertTrue(message.contains("the dump that DUMP DATA asks for cannot be written"), message);
            assertTrue(message.contains("server.directories.dumps.root"), message);
            assertTrue(message.contains("cannot be created or is not a writable directory"), message);
            assertTrue(message.contains("The database is kept."), message);
            assertTrue(server.listed("victim"), "a drop whose dump could not be written committed");
            assertEquals(1, server.kept("victim"));
            log.await(
                    "action=DROPPED_STORE_DUMP",
                    "resource=victim",
                    "outcome=REFUSED",
                    "reason=DUMPS_DIRECTORY_UNUSABLE");
            var refusal = log.actionEvents().stream()
                    .filter(event ->
                            "DROPPED_STORE_DUMP".equals(event.get("action")) && "REFUSED".equals(event.get("outcome")))
                    .findFirst()
                    .orElseThrow();
            assertEquals("neo4j", refusal.get("executingUser"), "the refusal does not name who ran the command");
        }
    }

    /**
     * A store directory replaced by a link to another database's directory is refused before the commit: the dump
     * would hold the other database, and the deletion that follows would delete it.
     */
    @Test
    void aStoreDirectoryLinkedToAnotherDatabaseIsRefusedBeforeTheCommit() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            run(server.admin, "system", "STOP DATABASE victim");
            Path moved = linkStore("victim", "other");

            var refused = assertThrows(
                    Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));

            assertTrue(refused.getMessage().contains("symbolic link"), refused.getMessage());
            assertTrue(server.listed("victim"), "a drop of a linked store directory committed");
            assertTrue(Files.isSymbolicLink(store("victim")), "the link was removed");
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertTrue(dumps("victim").isEmpty(), "another database's files were dumped as the dropped one's");
            assertTrue(hasFiles(store("other")), "another database's store was deleted");
            assertEquals(1, server.kept("other"), "another database lost its data");
            log.await(
                    "action=DROPPED_STORE_DUMP",
                    "resource=victim",
                    "outcome=REFUSED",
                    "reason=DATABASE_DIRECTORY_LINKED");
        }
    }

    /**
     * A dump still owed when the store directory has since become a link to another database's directory is not
     * written from that directory, and the deletion does not delete it: the drop stays pending and every file is
     * kept. Replacing the link with the directory and restarting completes the drop.
     */
    @Test
    void aDumpOwedForAStoreDirectoryLinkedToAnotherDatabaseNeitherDumpsNorDeletesIt() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            faults.dumpFails = true;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));
            faults.dumpFails = false;
            assertFalse(server.listed("victim"), "the drop committed");
            // Closed, so that nothing but the drop's own checks keeps its files from being dumped and deleted.
            run(server.admin, "system", "STOP DATABASE other");
        }
        Path moved = linkStore("victim", "other");
        try (var server = start(false)) {
            assertTrue(Files.isSymbolicLink(store("victim")), "the link was removed");
            assertTrue(dumps("victim").isEmpty(), "another database's files were dumped as the dropped one's");
            assertTrue(hasFiles(store("other")), "another database's store was deleted");
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertTrue(Files.exists(transactionLogs("victim")), "the dropped transaction logs were deleted");
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=FAILED");

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"), "the name was opened while the drop is pending");
            run(server.admin, "system", "START DATABASE other");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
        Files.delete(store("victim"));
        Files.move(moved, store("victim"));
        try (var server = start(false)) {
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");
            assertFalse(Files.exists(store("victim")), "the dropped store survived the restart");
            assertEquals(1, dumps("victim").size());
            assertEquals(1, server.restored(dumps("victim").get(0)), "the dump does not hold the dropped data");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
    }

    /**
     * A deletion still owed by a plain drop when the store directory has since become a link to another
     * database's directory does not delete that directory: the drop stays pending and every file is kept. Moving
     * both of the dropped database's directories away completes the drop.
     */
    @Test
    void aDeletionOwedForAStoreDirectoryLinkedToAnotherDatabaseDoesNotDeleteIt() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            faults.deletionFails = true;
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));
            faults.deletionFails = false;
            assertFalse(server.listed("victim"), "the drop committed");
            run(server.admin, "system", "STOP DATABASE other");
        }
        Path moved = linkStore("victim", "other");
        try (var server = start(false)) {
            assertTrue(Files.isSymbolicLink(store("victim")), "the link was removed");
            assertTrue(hasFiles(store("other")), "another database's store was deleted");
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertTrue(Files.exists(transactionLogs("victim")), "the dropped transaction logs were deleted");
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=FAILED");

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
            assertFalse(server.listed("victim"), "the name was opened while the drop is pending");
            run(server.admin, "system", "START DATABASE other");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
        Files.move(store("victim"), directory.resolve("moved-link"));
        Files.move(transactionLogs("victim"), directory.resolve("moved-victim-logs"));
        try (var server = start(false)) {
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");
            assertEquals(1, server.kept("other"), "another database lost its data");
            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
        }
    }

    /**
     * A plain drop of a stopped database whose store directory was replaced by a link to another database's,
     * while the server runs, is refused before it commits: nothing changes and every file is kept. Replacing the
     * link with the directory lets the same command drop it.
     */
    @Test
    void aPlainDropOfAStoreDirectoryLinkedToAnotherDatabaseIsRefusedBeforeTheCommit() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            run(server.admin, "system", "STOP DATABASE victim");
            Path moved = linkStore("victim", "other");

            var refused = assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));

            assertTrue(refused.getMessage().contains("symbolic link"), refused.getMessage());
            assertTrue(server.listed("victim"), "a drop of a store directory linked to another database's committed");
            assertTrue(Files.isSymbolicLink(store("victim")), "the link was removed");
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertTrue(Files.exists(transactionLogs("victim")), "the dropped transaction logs were deleted");
            assertTrue(hasFiles(store("other")), "another database's store was deleted");
            assertEquals(1, server.kept("other"), "another database lost its data");
            log.await(
                    "action=DROPPED_STORE_DELETION",
                    "resource=victim",
                    "outcome=REFUSED",
                    "reason=DATABASE_DIRECTORY_LINKED");

            Files.delete(store("victim"));
            Files.move(moved, store("victim"));
            run(server.admin, "system", "DROP DATABASE victim");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")), "the dropped store was kept");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
    }

    /**
     * A plain drop of a database whose store directory is a link to another database's transaction logs is
     * refused before it commits, and both databases keep their files.
     */
    @Test
    void aPlainDropOfAStoreDirectoryLinkedToAnotherDatabasesTransactionLogsIsRefused() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            run(server.admin, "system", "STOP DATABASE victim");
            Path moved = directory.resolve("moved-victim");
            Files.move(store("victim"), moved);
            link(store("victim"), transactionLogs("other"));

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));

            assertTrue(server.listed("victim"), "a drop of a store directory linked to other files committed");
            assertTrue(hasFiles(transactionLogs("other")), "another database's transaction logs were deleted");
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
    }

    /**
     * A plain drop of a database whose store directory is a link into the configuration directory, configured
     * outside the home, is refused before it commits, and the configuration files are kept.
     */
    @Test
    void aPlainDropOfAStoreDirectoryLinkedIntoAnExternalConfigurationDirectoryIsRefused() throws Exception {
        assertDropLinkedIntoServerDirectoryRefused(GraphDatabaseSettings.configuration_directory);
    }

    /**
     * A plain drop of a database whose store directory is a link into the seeds directory, configured outside the
     * home, is refused before it commits, and the seeds are kept.
     */
    @Test
    void aPlainDropOfAStoreDirectoryLinkedIntoAnExternalSeedsDirectoryIsRefused() throws Exception {
        assertDropLinkedIntoServerDirectoryRefused(GraphDatabaseSettings.seeds_path);
    }

    private void assertDropLinkedIntoServerDirectoryRefused(Setting<Path> setting) throws Exception {
        Path external = directory.resolve("external");
        Path target = Files.createDirectories(external.resolve("inner"));
        Path kept = Files.writeString(target.resolve("kept"), "kept");
        try (var server = new Server(home, log, faults, true, Map.of(setting, external))) {
            server.createVictim();
            run(server.admin, "system", "STOP DATABASE victim");
            Path moved = directory.resolve("moved-victim");
            Files.move(store("victim"), moved);
            link(store("victim"), target);

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));

            assertTrue(server.listed("victim"), "a drop of a store directory linked to server files committed");
            assertTrue(Files.isSymbolicLink(store("victim")), "the link was removed");
            assertEquals("kept", Files.readString(kept));
            assertTrue(hasFiles(moved), "the dropped database's own store was deleted");
            assertTrue(hasFiles(transactionLogs("victim")), "the transaction logs were deleted");
            log.await(
                    "action=DROPPED_STORE_DELETION",
                    "resource=victim",
                    "outcome=REFUSED",
                    "reason=DATABASE_DIRECTORY_LINKED");

            Files.delete(store("victim"));
            Files.move(moved, store("victim"));
            run(server.admin, "system", "DROP DATABASE victim");
            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(store("victim")), "the dropped store was kept");
            assertEquals("kept", Files.readString(kept));
        }
    }

    /**
     * As in Neo4j, a plain drop of a database whose transaction-log directory is a link removes the link and keeps
     * what it points to; the security log says so and names it. The name is free again.
     */
    @Test
    void aPlainDropOfALinkedTransactionLogDirectoryRemovesTheLinkAndKeepsItsTarget() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "STOP DATABASE victim");
            Path logs = directory.resolve("victim-logs");
            Files.move(transactionLogs("victim"), logs);
            link(transactionLogs("victim"), logs);

            run(server.admin, "system", "DROP DATABASE victim");

            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(transactionLogs("victim"), LinkOption.NOFOLLOW_LINKS), "the link was kept");
            assertTrue(hasFiles(logs), "what the link points to was deleted");
            assertFalse(Files.exists(store("victim")), "the dropped store was kept");
            log.await(
                    "action=DROPPED_STORE_LINK",
                    "resource=victim",
                    "reason=LINK_REMOVED_TARGET_KEPT",
                    "target=" + logs.toRealPath());

            run(server.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, server.kept("victim"), "the re-created database serves the dropped data");
        }
    }

    /**
     * A drop that asks for a dump of a database whose transaction-log directory is a link is refused before it
     * commits: the dump writer does not follow the link.
     */
    @Test
    void aDumpOfALinkedTransactionLogDirectoryIsRefusedBeforeTheCommit() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            run(server.admin, "system", "STOP DATABASE victim");
            Path logs = directory.resolve("victim-logs");
            Files.move(transactionLogs("victim"), logs);
            link(transactionLogs("victim"), logs);

            var refused = assertThrows(
                    Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim DUMP DATA"));

            assertTrue(refused.getMessage().contains("transaction-log directory"), refused.getMessage());
            assertTrue(server.listed("victim"), "a drop whose dump cannot be written committed");
            assertTrue(Files.isSymbolicLink(transactionLogs("victim")), "the link was removed");
            assertTrue(hasFiles(logs));
            log.await(
                    "action=DROPPED_STORE_DUMP",
                    "resource=victim",
                    "outcome=REFUSED",
                    "reason=DATABASE_DIRECTORY_LINKED");
        }
    }

    /**
     * A drop of a database whose store directory is a link to a directory of its own outside the home and the
     * server's directories deletes that directory and the link; the security log names it. With DUMP DATA the dump
     * is written from there first. Neo4j's layout resolves a linked store directory to where it points and
     * deletes it there; here the link is made after the database was opened, where Neo4j's own drop would remove
     * only the link, and DozerDB deletes the target as a restart would.
     */
    @Test
    void aStoreDirectoryLinkedToItsOwnDirectoryOutsideIsDroppedWhereItPoints() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            run(server.admin, "system", "STOP DATABASE victim");
            Path target = directory.resolve("victim-store");
            Files.move(store("victim"), target);
            link(store("victim"), target);
            Path real = target.toRealPath();

            run(server.admin, "system", "DROP DATABASE victim");

            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(target), "the directory the store directory pointed to was kept");
            assertFalse(Files.exists(store("victim"), LinkOption.NOFOLLOW_LINKS), "the link was kept");
            assertEquals(1, server.kept("other"), "another database lost its data");
            log.await("action=DROPPED_STORE_LINK", "resource=victim", "reason=LINK_TARGET_DELETED", "target=" + real);

            server.createVictim();
            run(server.admin, "system", "STOP DATABASE victim");
            Files.move(store("victim"), target);
            link(store("victim"), target);

            run(server.admin, "system", "DROP DATABASE victim DUMP DATA");

            assertFalse(server.listed("victim"));
            assertFalse(Files.exists(target), "the directory the store directory pointed to was kept");
            assertEquals(1, dumps("victim").size(), "the data was deleted and no dump of it was written");
            assertEquals(1, server.restored(dumps("victim").get(0)), "the dump does not hold the dropped data");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
    }

    /**
     * A stopped database the server registered while its store directory was a link to another database's keeps
     * that directory in its layout. Its drop does not delete the other database's files through it, even once the
     * link has been replaced by the database's own directory: the drop stays pending until the next start.
     */
    @Test
    void aDatabaseRegisteredThroughALinkToAnotherDatabaseIsNotDeletedThroughIt() throws Exception {
        try (var server = start(true)) {
            server.createVictim();
            server.createWithMarker("other");
            run(server.admin, "system", "STOP DATABASE victim");
        }
        Path moved = linkStore("victim", "other");
        try (var server = start(false)) {
            Files.delete(store("victim"));
            Files.move(moved, store("victim"));

            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "DROP DATABASE victim"));

            assertFalse(server.listed("victim"), "the drop committed");
            assertTrue(hasFiles(store("other")), "another database's store was deleted");
            assertEquals(1, server.kept("other"), "another database lost its data");
            assertTrue(hasFiles(store("victim")), "the dropped files were deleted while the drop was refused");
            assertThrows(Neo4jException.class, () -> run(server.admin, "system", "CREATE DATABASE victim"));
        }
        try (var server = start(false)) {
            log.await("action=DROPPED_STORE_DELETION", "resource=victim", "outcome=COMPLETED");
            assertFalse(Files.exists(store("victim")), "the dropped store survived the restart");
            assertEquals(1, server.kept("other"), "another database lost its data");
        }
    }

    /**
     * Moves the database's store directory out of the data directory and puts a link to the target database's
     * store directory in its place, as an operator could.
     *
     * @return where the database's own store directory now is
     */
    private Path linkStore(String database, String target) throws IOException {
        Path moved = directory.resolve("moved-" + database);
        Files.move(store(database), moved);
        try {
            Files.createSymbolicLink(store(database), store(target));
        } catch (UnsupportedOperationException | IOException noLinks) {
            Files.move(moved, store(database));
            assumeTrue(false, "symbolic links cannot be made here");
        }
        return moved;
    }

    private static void link(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException noLinks) {
            assumeTrue(false, "symbolic links cannot be made here");
        }
    }

    private static boolean hasFiles(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return false;
        try (var entries = Files.list(directory)) {
            return entries.findAny().isPresent();
        }
    }

    private Path store(String database) {
        return home.resolve("data").resolve("databases").resolve(database);
    }

    private Path transactionLogs(String database) {
        return home.resolve("data").resolve("transactions").resolve(database);
    }

    private Path dumpsRoot() {
        return home.resolve("data").resolve("dumps");
    }

    /** The dumps of the database's drops: {@code <dumps root>/<name>-<time>-<id>/<name>.dump}, oldest first. */
    private List<Path> dumps(String database) throws IOException {
        if (!Files.isDirectory(dumpsRoot())) return List.of();
        try (var entries = Files.list(dumpsRoot())) {
            return entries.filter(entry -> entry.getFileName().toString().startsWith(database + "-"))
                    .map(entry -> entry.resolve(database + ".dump"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .toList();
        }
    }

    private static String permissions(Path path) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
    }

    private Server start(boolean first) {
        return new Server(home, log, faults, first, Map.of());
    }

    private static void run(Driver driver, String database, String query) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query).consume();
        }
    }

    private static void run(Driver driver, String database, String query, Map<String, Object> parameters) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query, parameters).consume();
        }
    }

    /** Changes the victim's files on disk, as an operator could, just before its dump is written. */
    private interface FileChange {
        void apply() throws IOException;
    }

    /**
     * Fails the writing of the victim's dump or the deletion of its files while the test asks for it, or changes
     * the victim's files just before the dump is written.
     */
    private static final class Faults implements DatabaseStoreInstrumentation {
        volatile boolean dumpFails;
        volatile boolean deletionFails;
        volatile FileChange beforeDump;

        @Override
        public void deletingStore(String databaseName) {
            if (databaseName.equals("victim") && deletionFails)
                throw new UncheckedIOException(new IOException("store deletion failed by the test"));
        }

        @Override
        public void dumpingStore(String databaseName) {
            if (!databaseName.equals("victim")) return;
            if (dumpFails) throw new UncheckedIOException(new IOException("dump failed by the test"));
            FileChange change = beforeDump;
            if (change != null) {
                try {
                    change.apply();
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }
    }

    /** One run of the server on the shared home directory, with an authenticated administrator. */
    private static final class Server implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;
        private final Path home;
        private int restorations;

        Server(
                Path home,
                SecurityLogFile log,
                DatabaseStoreInstrumentation instrumentation,
                boolean first,
                Map<Setting<Path>, Path> directories) {
            this.home = home;
            var builder = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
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
                    .withConfig(GraphDatabaseSettings.auth_enabled, true);
            directories.forEach(builder::withConfig);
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

        void createVictim() {
            createWithMarker("victim");
        }

        void createWithMarker(String database) {
            run(admin, "system", "CREATE DATABASE " + database);
            run(admin, database, "CREATE (:Kept)");
        }

        /**
         * Loads the dump into the files of a new database, has the server create that database over them, and
         * counts the marker nodes it serves.
         */
        long restored(Path dump) throws Exception {
            String name = "restored" + ++restorations;
            try (var fileSystem = new DefaultFileSystemAbstraction()) {
                new Loader(fileSystem).load(Neo4jLayout.of(home).databaseLayout(name), dump);
            }
            run(admin, "system", "CREATE DATABASE " + name);
            return kept(name);
        }

        /**
         * Runs a drop of the victim that asks for a dump. Whatever the server makes of the command, the files are
         * deleted only if a new dump was written, and a refused command leaves the database serving its data.
         *
         * @return whether the invariant held
         */
        boolean droppedWithADumpOrKept(String drop, List<Path> dumpsBefore) throws IOException {
            Path dumpsRoot = home.resolve("data").resolve("dumps");
            Path store = home.resolve("data").resolve("databases").resolve("victim");
            try {
                run(admin, "system", drop);
            } catch (Neo4jException refused) {
                return listed("victim") && kept("victim") == 1;
            }
            if (listed("victim") || Files.exists(store)) return false;
            if (!Files.isDirectory(dumpsRoot)) return false;
            try (var entries = Files.list(dumpsRoot)) {
                long dumps = entries.filter(entry -> Files.isRegularFile(entry.resolve("victim.dump")))
                        .count();
                return dumps == dumpsBefore.size() + 1;
            }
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
