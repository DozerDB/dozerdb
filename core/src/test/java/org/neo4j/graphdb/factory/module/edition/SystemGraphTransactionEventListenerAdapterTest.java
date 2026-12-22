/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.graphdb.factory.module.edition;

import static org.mockito.Mockito.*;
import static org.neo4j.configuration.GraphDatabaseSettings.initial_default_database;
import static org.neo4j.logging.LogAssertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.Config;
import org.neo4j.dbms.database.MultiDatabaseManager;
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.event.LabelEntry;
import org.neo4j.graphdb.event.PropertyEntry;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.kernel.database.DatabaseIdFactory;
import org.neo4j.kernel.database.NamedDatabaseId;
import org.neo4j.logging.AssertableLogProvider;
import org.neo4j.logging.internal.SimpleLogService;

/**
 * Unit tests for {@link SystemGraphTransactionEventListenerAdapter}, verifying status change
 * handling, deletion handling, and database creation after commit.
 *
 * <p>The adapter plans from what the transaction reports (property values, labels, element ids)
 * and never reads a node through the committing transaction, whose user may not see it: every
 * mocked node fails the test if it is read.</p>
 */
class SystemGraphTransactionEventListenerAdapterTest {

    private static final String TEST_DB_NAME = "testdb";
    private final NamedDatabaseId testDbId = DatabaseIdFactory.from(TEST_DB_NAME, UUID.randomUUID());

    private MultiDatabaseManager databaseManager;
    private GlobalModule globalModule;
    private AssertableLogProvider logProvider;
    private SystemGraphTransactionEventListenerAdapter adapter;
    private TransactionData txData;
    private Transaction transaction;
    private GraphDatabaseService databaseService;

    @BeforeEach
    void setup() {
        databaseManager = mock(MultiDatabaseManager.class);
        globalModule = mock(GlobalModule.class);
        final Config config = Config.defaults(initial_default_database, "neo4j");

        logProvider = new AssertableLogProvider(true);
        when(globalModule.getLogService()).thenReturn(new SimpleLogService(logProvider));
        when(globalModule.getGlobalConfig()).thenReturn(config);

        adapter = new SystemGraphTransactionEventListenerAdapter(databaseManager, globalModule);

        txData = mock(TransactionData.class);
        transaction = mock(Transaction.class);
        databaseService = mock(GraphDatabaseService.class);

        // Default: no assigned properties or labels, no created nodes
        when(txData.assignedNodeProperties()).thenReturn(Collections.emptyList());
        when(txData.assignedLabels()).thenReturn(Collections.emptyList());
        when(txData.createdNodes()).thenReturn(Collections.emptyList());
    }

    @Test
    void handleStatusChange_online_shouldStartDatabase() throws Exception {
        // given - status changing from offline to online
        new Changes().statusChange("node-1", "online", "offline").reported();
        when(databaseManager.committedDatabaseForElementId("node-1")).thenReturn(Optional.of(testDbId));

        // when - nothing happens until the transaction has committed
        commit();

        // then
        verify(databaseManager).startDatabase(testDbId);
        verify(databaseManager, never()).stopDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void handleStatusChange_offline_shouldStopDatabase() throws Exception {
        // given - status changing from online to offline
        new Changes().statusChange("node-1", "offline", "online").reported();
        when(databaseManager.committedDatabaseForElementId("node-1")).thenReturn(Optional.of(testDbId));

        // when - nothing happens until the transaction has committed
        commit();

        // then
        verify(databaseManager).stopDatabase(testDbId);
        verify(databaseManager, never()).startDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void handleStatusChange_unknown_shouldNotStartOrStop() throws Exception {
        // given - status changing to unknown value
        new Changes().statusChange("node-1", "unknown_status", "online").reported();
        when(databaseManager.committedDatabaseForElementId("node-1")).thenReturn(Optional.of(testDbId));

        // when - nothing happens until the transaction has committed
        commit();

        // then
        verify(databaseManager, never()).startDatabase(any(NamedDatabaseId.class));
        verify(databaseManager, never()).stopDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void statusChangesOfTwoDatabases_shouldEachTakeEffect() throws Exception {
        // given - one transaction stops two databases
        final NamedDatabaseId otherId = DatabaseIdFactory.from("otherdb", UUID.randomUUID());
        new Changes()
                .statusChange("node-1", "offline", "online")
                .statusChange("node-2", "offline", "online")
                .reported();
        when(databaseManager.committedDatabaseForElementId("node-1")).thenReturn(Optional.of(testDbId));
        when(databaseManager.committedDatabaseForElementId("node-2")).thenReturn(Optional.of(otherId));

        // when
        commit();

        // then
        verify(databaseManager).stopDatabase(testDbId);
        verify(databaseManager).stopDatabase(otherId);
    }

    @Test
    void statusChangeOfANodeThatIsNoCommittedDatabase_shouldDoNothing() throws Exception {
        // given
        new Changes().statusChange("node-1", "offline", "online").reported();
        when(databaseManager.committedDatabaseForElementId("node-1")).thenReturn(Optional.empty());

        // when
        commit();

        // then
        verify(databaseManager, never()).stopDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void createdDatabase_shouldBeCreatedAndStartedOnlyAfterCommit() throws Exception {
        // given - a database node created in this transaction
        new Changes().createdDatabase("node-1", TEST_DB_NAME, "online").reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenReturn(Set.of(testDbId));

        // when - nothing happens until the transaction has committed
        commit();

        // then
        final var order = inOrder(databaseManager);
        order.verify(databaseManager).createDatabase(testDbId);
        order.verify(databaseManager).startDatabase(testDbId);
    }

    @Test
    void databaseCreatedStopped_shouldBeCreatedButNotStarted() throws Exception {
        // given - one transaction creates a database and stops it again
        new Changes().createdDatabase("node-1", TEST_DB_NAME, "offline").reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenReturn(Set.of(testDbId));

        // when
        commit();

        // then
        verify(databaseManager).createDatabase(testDbId);
        verify(databaseManager, never()).startDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void replacedDatabase_shouldBeDroppedBeforeItsSuccessorIsCreated() throws Exception {
        // given - one transaction drops the database and creates a new one of the same name
        final NamedDatabaseId successorId = DatabaseIdFactory.from(TEST_DB_NAME, UUID.randomUUID());
        new Changes()
                .createdDatabase("node-2", TEST_DB_NAME, "online")
                .deletedDatabase("node-3", TEST_DB_NAME)
                .reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenReturn(Set.of(testDbId), Set.of(successorId));

        // when
        commit();

        // then - the old database goes first, the successor is resolved after the commit
        final var order = inOrder(databaseManager);
        order.verify(databaseManager).dropDatabase(testDbId);
        order.verify(databaseManager).createDatabase(successorId);
        order.verify(databaseManager).startDatabase(successorId);
    }

    @Test
    void createdSystemDatabase_shouldBeIgnored() throws Exception {
        assertCreationIgnored("system");
    }

    @Test
    void createdDefaultDatabase_shouldBeIgnored() throws Exception {
        assertCreationIgnored("neo4j");
    }

    private void assertCreationIgnored(final String name) throws Exception {
        new Changes().createdDatabase("node-1", name, "online").reported();

        commit();

        verify(databaseManager, never()).createDatabase(any());
        verify(databaseManager, never()).startDatabase(any(NamedDatabaseId.class));
    }

    @Test
    void beforeCommit_shouldDropOnDeletedLabel() throws Exception {
        // given - a node created with DELETED_DATABASE_LABEL
        new Changes().deletedDatabase("node-1", TEST_DB_NAME).reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenReturn(Set.of(testDbId));

        // when - nothing happens until the transaction has committed
        commit();

        // then
        verify(databaseManager).dropDatabase(testDbId);
    }

    @Test
    void aLookupThatFailsWhileADropIsPlanned_shouldFailTheTransaction() {
        // given - the committed databases cannot be listed
        new Changes().deletedDatabase("node-1", TEST_DB_NAME).reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenThrow(new IllegalStateException("lookup unavailable"));

        // when/then - the drop does not commit with nothing planned
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> adapter.beforeCommit(txData, transaction, databaseService));
    }

    @Test
    void aDropOfANameWithNoCommittedDatabase_shouldStillCloseItsRecordAfterCommit() throws Exception {
        // given - the dropped name resolves to no committed database
        new Changes().deletedDatabase("node-1", TEST_DB_NAME).reported();
        when(databaseManager.listAllNamedDatabaseIds()).thenReturn(Set.of());

        // when
        final Object state = adapter.beforeCommit(txData, transaction, databaseService);
        verify(databaseManager, never()).completePendingDrop(anyString());
        adapter.afterCommit(txData, state, databaseService);

        // then
        verify(databaseManager).completePendingDrop(TEST_DB_NAME);
        verify(databaseManager, never()).dropDatabase(any());
    }

    @Test
    void theDefaultDatabaseIsIgnoredWhateverTheCaseOfItsSetting() throws Exception {
        // given - the setting is written in another case than the normalised name the system graph holds
        when(globalModule.getGlobalConfig()).thenReturn(Config.defaults(initial_default_database, "Neo4j"));
        adapter = new SystemGraphTransactionEventListenerAdapter(databaseManager, globalModule);
        new Changes()
                .deletedDatabase("node-1", "neo4j")
                .createdDatabase("node-2", "neo4j", "online")
                .reported();

        // when
        final Object state = adapter.beforeCommit(txData, transaction, databaseService);
        adapter.afterCommit(txData, state, databaseService);

        // then - neither the drop nor the creation is acted on
        verify(databaseManager, never()).completePendingDrop(anyString());
        verify(databaseManager, never()).dropDatabase(any());
        verify(databaseManager, never()).createDatabase(any());
    }

    @Test
    void aCreatedName_shouldHaveItsEarlierDropCompletedBeforeCommit() throws Exception {
        // given
        new Changes().createdDatabase("node-1", TEST_DB_NAME, "online").reported();

        // when
        adapter.beforeCommit(txData, transaction, databaseService);

        // then
        verify(databaseManager).completePendingDrop(TEST_DB_NAME);
        verify(databaseManager, never()).createDatabase(any());
    }

    @Test
    void aCreatedNameWhoseEarlierDropCannotBeCompleted_shouldFailTheTransaction() {
        // given - the files a dropped database left under the name cannot be deleted
        new Changes().createdDatabase("node-1", TEST_DB_NAME, "online").reported();
        doThrow(new org.neo4j.dbms.api.DatabaseManagementException(
                        "Failed to drop the database.", new java.io.IOException("in use")))
                .when(databaseManager)
                .completePendingDrop(TEST_DB_NAME);

        // when/then
        org.junit.jupiter.api.Assertions.assertThrows(
                org.neo4j.dbms.api.DatabaseManagementException.class,
                () -> adapter.beforeCommit(txData, transaction, databaseService));
        verify(databaseManager, never()).createDatabase(any());
    }

    @Test
    void aDatabaseThatCannotBeResolvedForTheSecurityLogIsLoggedAsUnknown() throws Exception {
        // given - a user's STOP whose committed lookup fails once while the line is described
        final var evidence = evidenceLog();
        new Changes().statusChange("node-1", "offline", "online").reported();
        when(databaseManager.committedDatabaseForElementId("node-1"))
                .thenThrow(new IllegalStateException("lookup unavailable"))
                .thenReturn(Optional.of(testDbId));

        // when
        commitAsUser();

        // then - the database is stopped and the line is written, naming what is known
        verify(databaseManager).stopDatabase(testDbId);
        verify(evidence)
                .action(
                        eq("DATABASE_ADMINISTRATION"),
                        eq("unknown:status"),
                        eq(org.dozerdb.security.SecurityEvidenceLog.COMMITTED),
                        isNull(),
                        any(),
                        any());
        assertUnresolvedWarningNamesOnlyTheExceptionType();
    }

    @Test
    void aNodeThatCannotBeResolvedAndIsNoDatabaseNodeIsNotLoggedAsDatabaseAdministration() throws Exception {
        // given - a user changes a committed node that carries no database property (a user's credentials)
        final var evidence = evidenceLog();
        new Changes().assigned("node-1", "credentials", "new", "old").reported();
        when(databaseManager.committedDatabaseForElementId("node-1"))
                .thenThrow(new IllegalStateException("lookup unavailable"));

        // when
        commitAsUser();

        // then - no database administration is claimed for it, and the failure is still reported
        verify(evidence, never()).action(eq("DATABASE_ADMINISTRATION"), any(), any(), any(), any(), any());
        assertUnresolvedWarningNamesOnlyTheExceptionType();
    }

    private org.dozerdb.security.SecurityEvidenceLog evidenceLog() {
        final var evidence = mock(org.dozerdb.security.SecurityEvidenceLog.class);
        final var dependencies = new org.neo4j.collection.Dependencies();
        dependencies.satisfyDependency(evidence);
        when(globalModule.getGlobalDependencies()).thenReturn(dependencies);
        adapter = new SystemGraphTransactionEventListenerAdapter(databaseManager, globalModule);
        when(txData.username()).thenReturn("lifecycler");
        return evidence;
    }

    /** Runs both callbacks for a user's transaction, as the kernel does. */
    private void commitAsUser() throws Exception {
        final var kernel = mock(org.neo4j.kernel.api.KernelTransaction.class);
        final var userTransaction = mock(org.neo4j.kernel.impl.coreapi.TransactionImpl.class);
        when(userTransaction.kernelTransaction()).thenReturn(kernel);
        final Object state = adapter.beforeCommit(txData, userTransaction, databaseService);
        adapter.afterCommit(txData, state, databaseService);
    }

    private void assertUnresolvedWarningNamesOnlyTheExceptionType() {
        assertThat(logProvider)
                .forClass(SystemGraphTransactionEventListenerAdapter.class)
                .forLevel(AssertableLogProvider.Level.WARN)
                .containsMessages("could not be fully resolved for the security log", "IllegalStateException")
                .doesNotContainMessage("lookup unavailable");
    }

    /**
     * Runs both callbacks and checks that nothing acts on a database before the commit, other than completing
     * an earlier, committed drop under a name the transaction creates.
     */
    private void commit() throws Exception {
        final Object state = adapter.beforeCommit(txData, transaction, databaseService);
        verify(databaseManager, atLeast(0)).completePendingDrop(anyString());
        verifyNoMoreInteractions(ignoreStubs(databaseManager));
        adapter.afterCommit(txData, state, databaseService);
    }

    /** The changes one mocked transaction reports: property values, labels and created nodes. */
    private final class Changes {
        private final List<PropertyEntry<Node>> properties = new ArrayList<>();
        private final List<LabelEntry> labels = new ArrayList<>();
        private final List<Node> created = new ArrayList<>();

        Changes statusChange(final String elementId, final String value, final String committed) {
            return assigned(elementId, "status", value, committed);
        }

        Changes assigned(final String elementId, final String key, final Object value, final Object committed) {
            properties.add(
                    SystemGraphTransactionEventListenerAdapterTest.property(node(elementId), key, value, committed));
            return this;
        }

        Changes createdDatabase(final String elementId, final String name, final String status) {
            final Node node = node(elementId);
            created.add(node);
            labels.add(label(node, TopologyGraphDbmsModel.DATABASE_LABEL));
            properties.add(property(node, "name", name, null));
            properties.add(property(node, "status", status, null));
            return this;
        }

        Changes deletedDatabase(final String elementId, final String name) {
            final Node node = node(elementId);
            created.add(node);
            labels.add(label(node, TopologyGraphDbmsModel.DELETED_DATABASE_LABEL));
            properties.add(property(node, "name", name, null));
            return this;
        }

        void reported() {
            when(txData.assignedNodeProperties()).thenReturn(properties);
            when(txData.assignedLabels()).thenReturn(labels);
            when(txData.createdNodes()).thenReturn(created);
        }
    }

    /** A node that knows only its element id: any other call reads it through the committing transaction. */
    private static Node node(final String elementId) {
        final Node node = mock(Node.class, invocation -> {
            throw new AssertionError("node read through the committing transaction: "
                    + invocation.getMethod().getName());
        });
        doReturn(elementId).when(node).getElementId();
        return node;
    }

    @SuppressWarnings("unchecked")
    private static PropertyEntry<Node> property(
            final Node node, final String key, final Object value, final Object committed) {
        final PropertyEntry<Node> entry = mock(PropertyEntry.class);
        when(entry.entity()).thenReturn(node);
        when(entry.key()).thenReturn(key);
        when(entry.value()).thenReturn(value);
        when(entry.previouslyCommittedValue()).thenReturn(committed);
        return entry;
    }

    private static LabelEntry label(final Node node, final Label label) {
        final LabelEntry entry = mock(LabelEntry.class);
        when(entry.node()).thenReturn(node);
        when(entry.label()).thenReturn(label);
        return entry;
    }
}
