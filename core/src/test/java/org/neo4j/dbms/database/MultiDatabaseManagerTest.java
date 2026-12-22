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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.dozerdb.security.SecurityEvidenceLog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.mockito.InOrder;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.api.DatabaseExistsException;
import org.neo4j.dbms.api.DatabaseManagementException;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.io.fs.FileSystemAbstraction;
import org.neo4j.io.layout.DatabaseLayout;
import org.neo4j.io.layout.Neo4jLayout;
import org.neo4j.kernel.database.*;
import org.neo4j.logging.internal.NullLogService;
import org.neo4j.monitoring.ExceptionHandlerService;

/**
 * Unit tests for {@link MultiDatabaseManager}, verifying create, start, stop, and drop lifecycle operations.
 */
class MultiDatabaseManagerTest {

    private static final String TEST_DB_NAME = "testdb";

    private final Database mockDatabase = mock(Database.class);
    private final StandaloneDatabaseContext mockContext = mock(StandaloneDatabaseContext.class);
    private final NamedDatabaseId testDbId = DatabaseIdFactory.from(TEST_DB_NAME, UUID.randomUUID());

    private DatabaseRepository<StandaloneDatabaseContext> databaseRepository;
    private MultiDatabaseManager manager;
    private ExceptionHandlerService exceptionHandlerService;
    private final DroppedStores droppedStores = mock(DroppedStores.class);
    private final DroppedStoreDumps dumps = mock(DroppedStoreDumps.class);

    @BeforeEach
    void setup() {
        final Config config = Config.defaults(DozerDbSettings.max_databases, 5);
        final var globalModule = mock(GlobalModule.class);

        when(globalModule.getLogService()).thenReturn(NullLogService.getInstance());
        when(globalModule.getGlobalConfig()).thenReturn(config);

        final Dependencies dependencies = new Dependencies();
        final DatabaseOperationCounts.Counter counter = new DatabaseOperationCounts.Counter();
        dependencies.satisfyDependency(counter);
        when(globalModule.getGlobalDependencies()).thenReturn(dependencies);
        exceptionHandlerService = mock(ExceptionHandlerService.class);
        when(globalModule.getExceptionHandlerService()).thenReturn(exceptionHandlerService);

        databaseRepository = new DatabaseRepository<>(new MapCachingDatabaseIdRepository());

        // The factory returns our mock context for any database
        when(mockContext.database()).thenReturn(mockDatabase);
        when(mockDatabase.getNamedDatabaseId()).thenReturn(testDbId);

        manager = new MultiDatabaseManager(
                globalModule,
                databaseRepository,
                namedDatabaseId -> {
                    final StandaloneDatabaseContext ctx = mock(StandaloneDatabaseContext.class);
                    final Database db = mock(Database.class);
                    when(ctx.database()).thenReturn(db);
                    when(db.getNamedDatabaseId()).thenReturn(namedDatabaseId);
                    return ctx;
                },
                droppedStores,
                dumps);
    }

    @Test
    void createDatabase_shouldAddContextToRepository() {
        // when
        final StandaloneDatabaseContext result = manager.createDatabase(testDbId);

        // then
        assertThat(result).isNotNull();
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isPresent();
    }

    @Test
    void createDatabase_shouldThrowWhenLimitExceeded() {
        // given - fill up to limit (5)
        for (int i = 0; i < 5; i++) {
            final NamedDatabaseId id = DatabaseIdFactory.from("db" + i, UUID.randomUUID());
            manager.createDatabase(id);
        }

        // when/then
        assertThatThrownBy(() -> manager.createDatabase(testDbId))
                .isInstanceOf(DatabaseManagementException.class)
                .hasMessageContaining("exceeded the limit");
    }

    @Test
    void createDatabase_shouldRefuseAnIdThatIsAlreadyRegistered() throws Exception {
        // given - a running database
        final StandaloneDatabaseContext running = manager.createDatabase(testDbId);
        manager.startDatabase(testDbId);

        // when/then
        assertThatThrownBy(() -> manager.createDatabase(testDbId))
                .isInstanceOf(DatabaseExistsException.class)
                .hasMessageContaining(TEST_DB_NAME);

        // and the running context is still the registered one, untouched
        assertThat(databaseRepository.getDatabaseContext(testDbId)).containsSame(running);
        assertThat(databaseRepository.registeredDatabases()).hasSize(1);
        verify(running.database(), never()).stop();
    }

    @Test
    void createDatabase_shouldRefuseANameThatIsRegisteredUnderAnotherId() {
        // given - a database's store directory is named after the database
        final StandaloneDatabaseContext running = manager.createDatabase(testDbId);
        final NamedDatabaseId sameName = DatabaseIdFactory.from(TEST_DB_NAME, UUID.randomUUID());

        // when/then
        assertThatThrownBy(() -> manager.createDatabase(sameName))
                .isInstanceOf(DatabaseExistsException.class)
                .hasMessageContaining(TEST_DB_NAME);
        assertThat(databaseRepository.getDatabaseContext(testDbId)).containsSame(running);
        assertThat(databaseRepository.getDatabaseContext(sameName)).isEmpty();
    }

    @Test
    void createDatabase_shouldOpenANameAgainOnceItsDatabaseIsDropped() {
        // given - a replacement: the old database is dropped before its successor is created
        manager.createDatabase(testDbId);
        manager.dropDatabase(testDbId);
        final NamedDatabaseId successor = DatabaseIdFactory.from(TEST_DB_NAME, UUID.randomUUID());

        // when
        final StandaloneDatabaseContext created = manager.createDatabase(successor);

        // then
        assertThat(databaseRepository.getDatabaseContext(successor)).containsSame(created);
    }

    @Test
    void createDatabase_shouldRejectNull() {
        assertThatThrownBy(() -> manager.createDatabase(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void startDatabase_shouldReportStartFailureToExceptionHandler() throws Exception {
        doThrow(new RuntimeException("start boom")).when(mockDatabase).start();

        manager.startDatabase(mockContext);

        verify(exceptionHandlerService).raiseException(contains(TEST_DB_NAME), any(RuntimeException.class));
        verify(mockContext).fail(any(UnableToStartDatabaseException.class));
    }

    @Test
    void stopDatabase_shouldReportStopFailureToExceptionHandler() throws Exception {
        doThrow(new RuntimeException("stop boom")).when(mockDatabase).stop();

        manager.stopDatabase(mockContext);

        verify(exceptionHandlerService).raiseException(contains(TEST_DB_NAME), any(RuntimeException.class));
        verify(mockContext).fail(any());
    }

    @Test
    void startDatabase_byId_shouldStartDatabase() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);

        // when
        manager.startDatabase(testDbId);

        // then
        verify(ctx.database()).start();
    }

    @Test
    void startDatabase_shouldHandleFailureGracefully() {
        // given - no context exists for this ID, so .get() will throw
        final NamedDatabaseId unknownId = DatabaseIdFactory.from("unknown", UUID.randomUUID());

        // when/then - should not propagate exception
        assertDoesNotThrow(() -> manager.startDatabase(unknownId));
    }

    @Test
    void stopDatabase_byId_shouldDelegate() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);

        // when
        manager.stopDatabase(testDbId);

        // then
        verify(ctx.database()).stop();
    }

    @Test
    void stopDatabase_shouldWarnWhenNotFound() {
        // given
        final NamedDatabaseId unknownId = DatabaseIdFactory.from("unknown", UUID.randomUUID());

        // when/then - should not throw
        assertDoesNotThrow(() -> manager.stopDatabase(unknownId));
    }

    @Test
    void dropDatabase_shouldStopThenRemoveThenDrop() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);
        final Database db = ctx.database();

        // when
        manager.dropDatabase(testDbId);

        // then - verify ordering: stop -> prepareToDrop -> drop -> leftover files -> record
        final InOrder inOrder = inOrder(db, droppedStores);
        inOrder.verify(db).stop();
        inOrder.verify(db).prepareToDrop();
        inOrder.verify(db).drop();
        inOrder.verify(droppedStores).delete(TEST_DB_NAME);
        inOrder.verify(droppedStores).completed(TEST_DB_NAME);

        // and context should be removed from repository
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isEmpty();
    }

    @Test
    void dropDatabase_shouldWriteTheRequestedDumpAfterTheStopAndBeforeAnythingIsDeleted() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);
        final Database db = ctx.database();
        final var request = new DroppedStoreDumps.Request("deletion", 1L);
        when(droppedStores.pendingDump(TEST_DB_NAME)).thenReturn(Optional.of(request));
        when(dumps.write(TEST_DB_NAME, request)).thenReturn(Optional.of(Path.of("archive")));

        // when
        manager.dropDatabase(testDbId);

        // then
        final InOrder inOrder = inOrder(db, droppedStores, dumps);
        inOrder.verify(db).stop();
        inOrder.verify(dumps).write(TEST_DB_NAME, request);
        inOrder.verify(droppedStores)
                .logged(DroppedStoreDumps.ACTION_DUMP, TEST_DB_NAME, "COMPLETED", DroppedStores.REASON_DROP_COMMITTED);
        inOrder.verify(db).prepareToDrop();
        inOrder.verify(db).drop();
        inOrder.verify(droppedStores).delete(TEST_DB_NAME);
        inOrder.verify(droppedStores).completed(TEST_DB_NAME);
    }

    @Test
    void dropDatabase_shouldDeleteNothingWhenTheRequestedDumpCannotBeWritten() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);
        final Database db = ctx.database();
        final var request = new DroppedStoreDumps.Request("deletion", 1L);
        when(droppedStores.pendingDump(TEST_DB_NAME)).thenReturn(Optional.of(request));
        when(dumps.write(TEST_DB_NAME, request)).thenThrow(new IOException("no space"));

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.dropDatabase(testDbId));
        verify(db, never()).prepareToDrop();
        verify(db, never()).drop();
        verify(droppedStores, never()).delete(TEST_DB_NAME);
        verify(droppedStores, never()).completed(TEST_DB_NAME);
        verify(droppedStores)
                .logged(DroppedStoreDumps.ACTION_DUMP, TEST_DB_NAME, "FAILED", DroppedStoreDumps.REASON_NOT_WRITTEN);
    }

    @Test
    void dropDatabase_shouldRemoveAndDeleteNothingWhenTheDirectoriesAreNotTheDatabasesOwn() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);
        final Database db = ctx.database();
        final var request = new DroppedStoreDumps.Request("deletion", 1L);
        when(droppedStores.pendingDump(TEST_DB_NAME)).thenReturn(Optional.of(request));
        doThrow(new DroppedStores.LinkedDirectoryException("linked", true))
                .when(droppedStores)
                .requireOwnDirectories(eq(TEST_DB_NAME), any());

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.dropDatabase(testDbId));
        verify(db).stop();
        verify(dumps, never()).write(any(), any());
        verify(droppedStores)
                .logged(DroppedStores.ACTION_DELETION, TEST_DB_NAME, "REFUSED", DroppedStores.REASON_DIRECTORY_LINKED);
        verify(db, never()).prepareToDrop();
        verify(db, never()).drop();
        verify(droppedStores, never()).delete(TEST_DB_NAME);
        verify(droppedStores, never()).completed(TEST_DB_NAME);
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isPresent();
    }

    @Test
    void dropDatabase_shouldRemoveLinksBeforeTheDatabasesOwnDropAndDeleteALinkedStoreAfterIt() throws Exception {
        // given
        final StandaloneDatabaseContext ctx = manager.createDatabase(testDbId);
        final Database db = ctx.database();
        final Path target = Path.of("elsewhere", "store");
        when(droppedStores.removeLinks(eq(TEST_DB_NAME), any())).thenReturn(Optional.of(target));

        // when
        manager.dropDatabase(testDbId);

        // then
        final InOrder inOrder = inOrder(db, droppedStores);
        inOrder.verify(droppedStores).requireOwnDirectories(eq(TEST_DB_NAME), any());
        inOrder.verify(db).prepareToDrop();
        inOrder.verify(droppedStores).removeLinks(eq(TEST_DB_NAME), any());
        inOrder.verify(db).drop();
        inOrder.verify(droppedStores).delete(TEST_DB_NAME);
        inOrder.verify(droppedStores).deleteLinkedStore(TEST_DB_NAME, target);
        inOrder.verify(droppedStores).completed(TEST_DB_NAME);
    }

    @Test
    void dropDatabase_shouldDeleteNothingWhenTheDumpRequestCannotBeRead() throws Exception {
        // given
        manager.createDatabase(testDbId);
        when(droppedStores.pendingDump(TEST_DB_NAME)).thenThrow(new IllegalStateException("unreadable"));

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.dropDatabase(testDbId));
        verify(droppedStores, never()).delete(TEST_DB_NAME);
        verify(droppedStores, never()).completed(TEST_DB_NAME);
    }

    @Test
    void dropDatabase_shouldWriteNoDumpThatWasNotAskedFor() throws Exception {
        // given
        manager.createDatabase(testDbId);

        // when
        manager.dropDatabase(testDbId);

        // then
        verifyNoInteractions(dumps);
        verify(droppedStores).delete(TEST_DB_NAME);
    }

    @Test
    void dropDatabase_shouldDeleteTheFilesWhenThereIsNoStoreToDump() throws Exception {
        // given
        final NamedDatabaseId unknownId = DatabaseIdFactory.from("unknown", UUID.randomUUID());
        final var request = new DroppedStoreDumps.Request("deletion", 1L);
        when(droppedStores.pending()).thenReturn(Set.of("unknown"));
        when(droppedStores.pendingDump("unknown")).thenReturn(Optional.of(request));
        when(dumps.write("unknown", request)).thenReturn(Optional.empty());

        // when
        manager.dropDatabase(unknownId);

        // then
        verify(droppedStores)
                .logged(DroppedStoreDumps.ACTION_DUMP, "unknown", "FAILED", DroppedStoreDumps.REASON_NO_STORE);
        verify(droppedStores).delete("unknown");
        verify(droppedStores).completed("unknown");
    }

    @Test
    void dropDatabase_shouldWarnWhenNotFound() throws Exception {
        // given
        final NamedDatabaseId unknownId = DatabaseIdFactory.from("unknown", UUID.randomUUID());

        // when/then - should not throw
        assertDoesNotThrow(() -> manager.dropDatabase(unknownId));

        // and no file is deleted: nothing says that a deletion is pending under the name
        verify(droppedStores, never()).delete("unknown");
    }

    @Test
    void dropDatabase_shouldDeleteTheFilesAnUnregisteredDatabaseLeftPending() throws Exception {
        // given
        final NamedDatabaseId unknownId = DatabaseIdFactory.from("unknown", UUID.randomUUID());
        when(droppedStores.pending()).thenReturn(Set.of("unknown"));

        // when
        manager.dropDatabase(unknownId);

        // then
        final InOrder inOrder = inOrder(droppedStores);
        inOrder.verify(droppedStores).delete("unknown");
        inOrder.verify(droppedStores).completed("unknown");
    }

    @Test
    void dropDatabase_shouldLeaveTheDeletionPendingWhenFilesRemain() throws Exception {
        // given
        manager.createDatabase(testDbId);
        doThrow(new IOException("in use")).when(droppedStores).delete(TEST_DB_NAME);

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.dropDatabase(testDbId));
        verify(droppedStores, never()).completed(TEST_DB_NAME);
    }

    @Test
    void createDatabase_shouldRefuseANameWhoseDroppedStoreRemains() {
        // given
        when(droppedStores.pending()).thenReturn(Set.of(TEST_DB_NAME));

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.createDatabase(testDbId));
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isEmpty();
        verify(droppedStores)
                .logged(DroppedStores.ACTION_OPEN, TEST_DB_NAME, "REFUSED", DroppedStores.REASON_STORE_REMAINS);
    }

    @Test
    void createDatabase_shouldRefuseWhenTheDroppedStoresCannotBeRead() {
        // given
        when(droppedStores.pending()).thenThrow(new IllegalStateException("system database unavailable"));

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.createDatabase(testDbId));
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isEmpty();
        verify(droppedStores)
                .logged(DroppedStores.ACTION_OPEN, TEST_DB_NAME, "REFUSED", DroppedStores.REASON_RECORD_UNREADABLE);
    }

    @Test
    void completePendingDrop_shouldNeverStopOrDeleteTheSystemDatabase() throws Exception {
        // given - a record names the system database, which is registered and running
        final Database system =
                manager.createDatabase(NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID).database();
        when(droppedStores.pending()).thenReturn(Set.of("system"));

        // when/then
        assertThatThrownBy(() -> manager.completePendingDrop("system"))
                .isInstanceOf(DatabaseManagementException.class)
                .hasMessageContaining("never dropped");
        assertProtected(system, "system");
    }

    @Test
    void completePendingDrops_shouldNeverStopOrDeleteTheRunningDefaultDatabase() throws Exception {
        // given - a record names the default database, which is registered and running
        final Database defaultDatabase = manager.createDatabase(DatabaseIdFactory.from("neo4j", UUID.randomUUID()))
                .database();
        when(droppedStores.pending()).thenReturn(Set.of("neo4j"));

        // when - the start goes on
        manager.completePendingDrops();

        // then
        assertProtected(defaultDatabase, "neo4j");
    }

    @Test
    void dropDatabase_shouldRefuseTheRunningDefaultDatabase() throws Exception {
        // given
        final NamedDatabaseId defaultId = DatabaseIdFactory.from("neo4j", UUID.randomUUID());
        final Database defaultDatabase = manager.createDatabase(defaultId).database();

        // when/then
        assertThrows(DatabaseManagementException.class, () -> manager.dropDatabase(defaultId));
        assertProtected(defaultDatabase, "neo4j");
    }

    @Test
    void completePendingDrops_shouldDeleteFilesDroppedUnderTheDefaultNameBeforeTheDefaultDatabaseRuns()
            throws Exception {
        // given - the default database is not registered yet, as at the start of the server
        when(droppedStores.pending()).thenReturn(Set.of("neo4j"));

        // when
        manager.completePendingDrops();

        // then
        final InOrder inOrder = inOrder(droppedStores);
        inOrder.verify(droppedStores).delete("neo4j");
        inOrder.verify(droppedStores).completed("neo4j");
    }

    private void assertProtected(final Database database, final String name) throws Exception {
        verify(database, never()).stop();
        verify(database, never()).prepareToDrop();
        verify(database, never()).drop();
        verify(droppedStores, never()).delete(anyString());
        verify(droppedStores, never()).completed(anyString());
        verify(droppedStores, never()).logged(eq(DroppedStores.ACTION_DELETION), eq(name), anyString(), anyString());
        assertThat(databaseRepository.registeredDatabases().keySet())
                .extracting(NamedDatabaseId::name)
                .contains(name);
    }

    @Test
    void completePendingDrops_shouldDeleteEachStoreAndKeepAFailedOnePending() throws Exception {
        // given
        when(droppedStores.pending()).thenReturn(new java.util.TreeSet<>(Set.of("gone", "stuck")));
        doThrow(new IOException("in use")).when(droppedStores).delete("stuck");

        // when
        manager.completePendingDrops();

        // then
        verify(droppedStores).completed("gone");
        verify(droppedStores, never()).completed("stuck");
        verify(droppedStores)
                .logged(DroppedStores.ACTION_DELETION, "gone", "COMPLETED", DroppedStores.REASON_DROP_COMMITTED);
        verify(droppedStores)
                .logged(DroppedStores.ACTION_DELETION, "stuck", "FAILED", DroppedStores.REASON_EFFECTS_POSSIBLE);
    }

    @Test
    void aPendingDropChecksTheCurrentConfiguredDirectoryAndKeepsTheNameClosed(@TempDir Path directory)
            throws Exception {
        final Path current = directory.resolve("current");
        final Path first = Files.createDirectory(directory.resolve("first"));
        final Path second = Files.createDirectory(directory.resolve("second"));
        link(current, first);
        final Config config = Config.newBuilder()
                .set(GraphDatabaseSettings.neo4j_home, directory.resolve("home"))
                .set(GraphDatabaseSettings.logs_directory, current)
                .build();
        final Neo4jLayout layout = mock(Neo4jLayout.class, AdditionalAnswers.delegatesTo(Neo4jLayout.of(config)));
        final Path store = Files.createDirectory(second.resolve(TEST_DB_NAME));
        final Path marker = Files.writeString(store.resolve("marker"), "kept");
        // Supply the resolved store as the layout would. All deletion calls below end at the mock.
        doReturn(DatabaseLayout.ofFlat(store)).when(layout).databaseLayout(TEST_DB_NAME);
        final var reach =
                new DroppedStores(null, mock(FileSystemAbstraction.class), layout, SecurityEvidenceLog.NONE, config);
        doAnswer(call -> {
                    reach.requireOwnDirectories(TEST_DB_NAME, Optional.empty(), Set.of());
                    return null;
                })
                .when(droppedStores)
                .requireOwnDirectories(TEST_DB_NAME, Optional.empty());
        when(droppedStores.pending()).thenReturn(Set.of(TEST_DB_NAME));
        doThrow(new AssertionError("The retry reached store deletion"))
                .when(droppedStores)
                .delete(TEST_DB_NAME);

        Files.delete(current);
        link(current, second);
        assertThatThrownBy(() -> manager.completePendingDrop(TEST_DB_NAME))
                .isInstanceOf(DatabaseManagementException.class)
                .hasCauseInstanceOf(DroppedStores.LinkedDirectoryException.class);
        verify(droppedStores, never()).delete(TEST_DB_NAME);
        verify(droppedStores, never()).completed(TEST_DB_NAME);
        assertThatThrownBy(() -> manager.createDatabase(testDbId))
                .isInstanceOf(DatabaseManagementException.class)
                .hasMessageContaining("is not opened");
        assertThat(databaseRepository.getDatabaseContext(testDbId)).isEmpty();
        assertThat(marker).hasContent("kept");
    }

    @Test
    void completePendingDrop_shouldLeaveANameWithoutAPendingDeletionAlone() throws Exception {
        // when
        manager.completePendingDrop(TEST_DB_NAME);

        // then
        verify(droppedStores, never()).delete(TEST_DB_NAME);
        verify(droppedStores, never()).completed(TEST_DB_NAME);
    }

    @Test
    void namedDatabaseIdFromNode_shouldExtractCorrectly() {
        // given
        final String name = "mydb";
        final UUID uuid = UUID.randomUUID();
        final Node mockNode = mock(Node.class);
        when(mockNode.getProperty("name")).thenReturn(name);
        when(mockNode.getProperty("uuid")).thenReturn(uuid.toString());

        // when
        final NamedDatabaseId result = manager.namedDatabaseIdFromNode(mockNode);

        // then
        assertThat(result.name()).isEqualTo(name);
        assertThat(result.databaseId().uuid()).isEqualTo(uuid);
    }

    /** Makes a symbolic link, or skips the test where the host cannot make one. */
    private static void link(final Path link, final Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException noLinks) {
            assumeTrue(false, "symbolic links cannot be made here");
        }
    }
}
