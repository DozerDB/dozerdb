/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.dbms.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.io.fs.DefaultFileSystemAbstraction;
import org.neo4j.io.layout.Neo4jLayout;

/**
 * Unit tests of {@link DroppedStoreDumps} around the writing itself, which the integration test covers with a
 * real store: where a dump goes, which names are refused, and when nothing is written.
 */
class DroppedStoreDumpsTest {
    private static final DroppedStoreDumps.Request REQUEST =
            new DroppedStoreDumps.Request("3f2a9c1e-0000-4000-8000-000000000000", 1_795_000_000_000L);

    @TempDir
    Path home;

    /** Outside the Neo4j home and every server directory. */
    @TempDir
    Path outside;

    private final DefaultFileSystemAbstraction fileSystem = new DefaultFileSystemAbstraction();
    private Config config;
    private Neo4jLayout layout;
    private DroppedStoreDumps dumps;

    @BeforeEach
    void setup() {
        config = Config.defaults(GraphDatabaseSettings.neo4j_home, home);
        layout = Neo4jLayout.of(config);
        dumps = new DroppedStoreDumps(fileSystem, layout, config);
    }

    @AfterEach
    void close() throws IOException {
        fileSystem.close();
    }

    @Test
    void anArchiveAnEarlierAttemptCompletedIsKeptAndNotWrittenAgain() throws IOException {
        Files.createDirectories(layout.databasesDirectory().resolve("sales"));
        final Path archive =
                dumpsRoot().resolve("sales-20261118T110640Z-3f2a9c1e").resolve("sales.dump");
        Files.createDirectories(archive.getParent());
        Files.writeString(archive, "whole");

        assertThat(dumps.write("sales", REQUEST)).contains(archive);

        assertThat(archive).hasContent("whole");
    }

    @Test
    void nothingIsWrittenForADatabaseWithoutAStoreDirectory() throws IOException {
        assertThat(dumps.write("sales", REQUEST)).isEmpty();
        assertThat(dumpsRoot()).doesNotExist();
    }

    /** Transaction logs without their store are still data: they are not deleted as if nothing were there. */
    @Test
    void transactionLogsWithoutTheirStoreDirectoryAreNotTakenAsNothingToDump() throws IOException {
        final Path logs = layout.databaseLayout("sales").getTransactionLogsDirectory();
        Files.createDirectories(logs);
        Files.writeString(logs.resolve("neostore.transaction.db.0"), "log");

        assertThatThrownBy(() -> dumps.write("sales", REQUEST)).isInstanceOf(IOException.class);

        assertThat(logs.resolve("neostore.transaction.db.0")).hasContent("log");
    }

    @Test
    void aDumpsDirectoryWithLessFreeSpaceThanTheFilesIsRefused() throws IOException {
        final var databaseLayout = layout.databaseLayout("sales");
        Files.createDirectories(databaseLayout.databaseDirectory());
        Files.createDirectories(databaseLayout.getTransactionLogsDirectory());
        Files.write(databaseLayout.databaseDirectory().resolve("neostore"), new byte[3000]);
        Files.write(databaseLayout.getTransactionLogsDirectory().resolve("neostore.transaction.db.0"), new byte[1000]);

        assertThatThrownBy(() -> DroppedStoreDumps.requireDestination(config, "sales", Set.of(), directory -> 3999))
                .isInstanceOf(DroppedStoreDumps.NotEnoughSpaceException.class);
        DroppedStoreDumps.requireDestination(config, "sales", Set.of(), directory -> 4000);
    }

    /**
     * A transaction-log directory that is a link is refused before the commit, whatever the free space: the dump
     * writer does not follow it, so the dump would fail after the commit and leave the name closed.
     */
    @Test
    void aTransactionLogDirectoryThatIsALinkIsRefusedBeforeTheCommit() throws IOException {
        final var databaseLayout = layout.databaseLayout("sales");
        Files.createDirectories(databaseLayout.databaseDirectory());
        Files.write(databaseLayout.databaseDirectory().resolve("neostore"), new byte[3000]);
        final Path logs = Files.createDirectories(home.resolve("other-disk").resolve("logs"));
        Files.write(logs.resolve("neostore.transaction.db.0"), new byte[1000]);
        Files.createDirectories(databaseLayout.getTransactionLogsDirectory().getParent());
        link(databaseLayout.getTransactionLogsDirectory(), logs);

        assertThatThrownBy(() ->
                        DroppedStoreDumps.requireDestination(config, "sales", Set.of(), directory -> Long.MAX_VALUE))
                .isInstanceOfSatisfying(
                        DroppedStores.LinkedDirectoryException.class,
                        linked -> assertThat(linked.store()).isFalse());
    }

    /**
     * A store directory linked to another database's directory is refused before the commit, and so is one linked
     * to another database's transaction logs or into a server directory such as the plugins directory. One linked
     * to a directory of its own outside the home and the server's directories is measured there, where the dump
     * reads it, as Neo4j's layout resolves it.
     */
    @Test
    void aStoreDirectoryLinkedToAnotherDatabaseIsRefusedBeforeTheCommitAndOneOfItsOwnIsMeasured() throws IOException {
        final Path other = Files.createDirectories(layout.databasesDirectory().resolve("other"));
        Files.write(other.resolve("neostore"), new byte[3000]);
        final Path otherLogs =
                Files.createDirectories(layout.databaseLayout("other").getTransactionLogsDirectory());
        final Path store = Files.createDirectories(outside.resolve("other-disk").resolve("store"));
        Files.write(store.resolve("neostore"), new byte[3000]);
        final Path plugins = Files.createDirectories(config.get(GraphDatabaseSettings.plugin_dir));
        link(layout.databasesDirectory().resolve("sales"), other);
        link(layout.databasesDirectory().resolve("archive"), otherLogs);
        link(layout.databasesDirectory().resolve("orders"), store);
        link(layout.databasesDirectory().resolve("addons"), plugins);

        for (final String name : new String[] {"sales", "archive", "addons"}) {
            assertThatThrownBy(() -> DroppedStoreDumps.requireDestination(
                            config, name, Set.of("other"), directory -> Long.MAX_VALUE))
                    .as(name)
                    .isInstanceOfSatisfying(
                            DroppedStores.LinkedDirectoryException.class,
                            linked -> assertThat(linked.store()).isTrue());
        }
        assertThatThrownBy(() ->
                        DroppedStoreDumps.requireDestination(config, "orders", Set.of("other"), directory -> 2999))
                .isInstanceOf(DroppedStoreDumps.NotEnoughSpaceException.class);
        DroppedStoreDumps.requireDestination(config, "orders", Set.of("other"), directory -> 3000);
        assertThat(Files.size(other.resolve("neostore"))).isEqualTo(3000);
        assertThat(Files.size(store.resolve("neostore"))).isEqualTo(3000);
    }

    /**
     * A store directory that is a link to another database's directory in the databases directory is not that
     * database's: it is neither dumped nor taken for nothing to dump, and the other database's files are kept.
     */
    @Test
    void aStoreDirectoryLinkedToAnotherDatabaseIsRefusedAndKept() throws IOException {
        final Path other = Files.createDirectories(layout.databasesDirectory().resolve("other"));
        Files.writeString(other.resolve("neostore"), "other");
        link(layout.databasesDirectory().resolve("sales"), other);

        assertThatThrownBy(() -> dumps.write("sales", REQUEST))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

        assertThat(other.resolve("neostore")).hasContent("other");
        assertThat(layout.databasesDirectory().resolve("sales")).isSymbolicLink();
        assertNoFileIn(dumpsRoot());
    }

    /** A transaction-log directory that is a link is not dumped; what it points to is kept and nothing is left. */
    @Test
    void aTransactionLogDirectoryThatIsALinkIsNotDumpedAndKept() throws IOException {
        final var databaseLayout = layout.databaseLayout("sales");
        Files.createDirectories(databaseLayout.databaseDirectory());
        Files.writeString(databaseLayout.databaseDirectory().resolve("neostore"), "store");
        final Path logs = Files.createDirectories(home.resolve("other-disk").resolve("logs"));
        Files.writeString(logs.resolve("neostore.transaction.db.0"), "log");
        Files.createDirectories(databaseLayout.getTransactionLogsDirectory().getParent());
        link(databaseLayout.getTransactionLogsDirectory(), logs);

        assertThatThrownBy(() -> dumps.write("sales", REQUEST))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

        assertThat(logs.resolve("neostore.transaction.db.0")).hasContent("log");
        assertThat(databaseLayout.getTransactionLogsDirectory()).isSymbolicLink();
        assertThat(databaseLayout.databaseDirectory().resolve("neostore")).hasContent("store");
        assertNoFileIn(dumpsRoot());
    }

    /** The refusal of a linked directory before the commit has its own reason and says what is wrong. */
    @Test
    void aRefusalOfALinkedDirectoryNamesTheLink() {
        final IOException store = new DroppedStores.LinkedDirectoryException("store", true);
        final IOException logs = new DroppedStores.LinkedDirectoryException("logs", false);

        assertThat(DroppedStoreDumps.refusalReason(store)).isEqualTo(DroppedStores.REASON_DIRECTORY_LINKED);
        assertThat(DroppedStoreDumps.refusalReason(logs)).isEqualTo(DroppedStores.REASON_DIRECTORY_LINKED);
        assertThat(DroppedStoreDumps.refusalMessage("sales", store))
                .isEqualTo("Failed to delete the specified database 'sales': its store directory is a symbolic link"
                        + " to files that are not the database's alone (another database's, or a directory of the"
                        + " server), which the drop would delete. The database is kept.");
        assertThat(DroppedStoreDumps.refusalMessage("sales", logs))
                .isEqualTo("Failed to delete the specified database 'sales': the dump that DUMP DATA asks for cannot"
                        + " be written, because the database's transaction-log directory is a symbolic link, which"
                        + " the dump does not follow. The database is kept.");
    }

    private static void assertNoFileIn(final Path directory) throws IOException {
        if (!Files.exists(directory)) return;
        try (var files = Files.walk(directory)) {
            assertThat(files.filter(path -> !Files.isDirectory(path)).toList())
                    .as("files left in the dumps directory")
                    .isEmpty();
        }
    }

    /** A store directory linked into the dumps directory is neither dumped nor deleted: dumps are kept. */
    @Test
    void aStoreDirectoryLinkedIntoTheDumpsDirectoryIsRefusedAndKept() throws IOException {
        final Path dump = Files.createDirectories(dumpsRoot().resolve("other-20261120T101500Z-3f2a9c1e"));
        Files.writeString(dump.resolve("other.dump"), "dump");
        Files.createDirectories(layout.databasesDirectory());
        link(layout.databasesDirectory().resolve("sales"), dump);

        assertThatThrownBy(() -> dumps.write("sales", REQUEST))
                .isInstanceOf(DroppedStores.LinkedDirectoryException.class);

        assertThat(dump.resolve("other.dump")).hasContent("dump");
        try (var entries = Files.list(dumpsRoot())) {
            assertThat(entries.toList()).containsExactly(dump);
        }
    }

    /** A directory whose listing fails while it is counted, such as one removed meanwhile, needs no space. */
    @Test
    void aDirectoryThatFailsWhileItIsCountedIsSkippedLikeAVanishedFile() throws IOException {
        final var bytes = new DroppedStoreDumps.RegularFileBytes();

        assertThat(bytes.postVisitDirectory(home, new IOException("the listing failed")))
                .isEqualTo(FileVisitResult.CONTINUE);
        assertThat(bytes.visitFileFailed(home.resolve("gone"), new NoSuchFileException("gone")))
                .isEqualTo(FileVisitResult.CONTINUE);
        assertThat(bytes.total()).isZero();
    }

    /** The refusal before the commit says which setting names the directory and why it cannot take the dump. */
    @Test
    void aRefusalNamesTheDatabaseTheSettingAndWhy() {
        final IOException full = new DroppedStoreDumps.NotEnoughSpaceException("full");
        final IOException unusable = new IOException("not a directory");

        assertThat(DroppedStoreDumps.refusalReason(full)).isEqualTo(DroppedStoreDumps.REASON_NO_SPACE);
        assertThat(DroppedStoreDumps.refusalReason(unusable)).isEqualTo(DroppedStoreDumps.REASON_DESTINATION_UNUSABLE);
        assertThat(DroppedStoreDumps.refusalMessage("sales", full))
                .isEqualTo("Failed to delete the specified database 'sales': the dump that DUMP DATA asks for cannot"
                        + " be written, because the dumps directory (server.directories.dumps.root) has less free"
                        + " space than the database's store and transaction logs take. The database is kept.");
        assertThat(DroppedStoreDumps.refusalMessage("sales", unusable))
                .isEqualTo("Failed to delete the specified database 'sales': the dump that DUMP DATA asks for cannot"
                        + " be written, because the dumps directory (server.directories.dumps.root) cannot be"
                        + " created or is not a writable directory. The database is kept.");
    }

    @Test
    void theFreeSpaceIsReadFromTheDumpsDirectory() throws IOException {
        final var asked = new java.util.ArrayList<Path>();
        DroppedStoreDumps.requireDestination(config, "sales", Set.of(), directory -> {
            asked.add(directory);
            return Long.MAX_VALUE;
        });
        assertThat(asked).containsExactly(dumpsRoot());
    }

    @Test
    void aDumpsDirectoryTheServerCreatesIsOwnerOnly() throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        DroppedStoreDumps.requireDestination(config, "sales", Set.of());
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dumpsRoot())))
                .isEqualTo("rwx------");
    }

    @Test
    void refusesTheSystemDatabaseAndNamesThatAreNotOneDatabaseDirectory() throws IOException {
        Files.createDirectories(layout.databasesDirectory().resolve("system"));
        for (final String name : new String[] {"system", "SYSTEM", ".", "..", "../outside"}) {
            assertThatThrownBy(() -> dumps.write(name, REQUEST)).as(name).isInstanceOf(IOException.class);
        }
        assertThat(dumpsRoot()).doesNotExist();
    }

    @Test
    void theDumpsDirectoryIsCreatedWhenItIsMissing() throws IOException {
        DroppedStoreDumps.requireDestination(config, "sales", Set.of());
        assertThat(dumpsRoot()).isDirectory();
    }

    @Test
    void aDumpsDirectoryThatIsAFileIsRefused() throws IOException {
        Files.createDirectories(dumpsRoot().getParent());
        Files.writeString(dumpsRoot(), "not a directory");
        assertThatThrownBy(() -> DroppedStoreDumps.requireDestination(config, "sales", Set.of()))
                .isInstanceOf(IOException.class);
    }

    private static void link(final Path link, final Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException noLinks) {
            assumeTrue(false, "symbolic links cannot be made here");
        }
    }

    private Path dumpsRoot() {
        return config.get(GraphDatabaseSettings.database_dumps_root_path);
    }
}
