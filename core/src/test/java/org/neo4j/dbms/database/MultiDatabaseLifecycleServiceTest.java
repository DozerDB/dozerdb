/*
 * Copyright (c) "Neo4j"
 * Neo4j Sweden AB [http://neo4j.com]
 *
 * This file is part of Neo4j.
 *
 * Neo4j is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
/*
 *  Modifications Copyright (c) DozerDB
 *  https://dozerdb.org
 */
package org.neo4j.dbms.database;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.neo4j.configuration.GraphDatabaseSettings.DEFAULT_DATABASE_NAME;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.api.DatabaseManagementException;
import org.neo4j.graphdb.factory.module.GlobalModule;
import org.neo4j.kernel.database.*;
import org.neo4j.logging.NullLogProvider;
import org.neo4j.logging.internal.NullLogService;
import org.neo4j.monitoring.ExceptionHandlerService;

class MultiDatabaseLifecycleServiceTest {
    private static final String TEST_GDB1_NAME = "testGdb1";
    private static final String TEST_GDB2_NAME = "testGdb2";
    private final Database system = mock(Database.class);
    private final Database neo4j = mock(Database.class);
    private final Database testGdb1 = mock(Database.class);
    private final Database testGdb2 = mock(Database.class);
    private final DatabaseRepository<StandaloneDatabaseContext> databaseRepository =
            new DatabaseRepository<>(new SimpleDatabaseIdRepository());

    private MultiDatabaseManager multiDatabaseManager;

    private MultiDatabaseLifecycleService databaseLifecycles;

    private StandaloneDatabaseContext context = null;

    /** The names the context factory was asked to open a database for, in order. */
    private final java.util.List<String> opened = new java.util.ArrayList<>();

    @BeforeEach
    void setup() {
        Config config = Config.defaults(DozerDbSettings.max_databases, 100);
        var globalModule = mock(GlobalModule.class);

        when(globalModule.getLogService()).thenReturn(NullLogService.getInstance());
        when(globalModule.getGlobalConfig()).thenReturn(config);

        Dependencies dependencies = new Dependencies();
        DatabaseOperationCounts.Counter counter = new DatabaseOperationCounts.Counter();
        dependencies.satisfyDependency(counter);
        when(globalModule.getGlobalDependencies()).thenReturn(dependencies);
        when(globalModule.getExceptionHandlerService())
                .thenReturn(new ExceptionHandlerService(NullLogProvider.getInstance()));

        multiDatabaseManager = new MultiDatabaseManager(
                globalModule,
                databaseRepository,
                namedDatabaseId -> getContext(namedDatabaseId),
                mock(DroppedStores.class));
        databaseLifecycles = new MultiDatabaseLifecycleService(
                multiDatabaseManager, databaseRepository, DEFAULT_DATABASE_NAME, NullLogProvider.getInstance());
    }

    @Test
    void shouldCreateSystemOnInitThenStart() throws Exception {
        // when
        var lifecycle = databaseLifecycles.systemDatabaseStarter();
        lifecycle.init();

        // then
        assertThat(databaseRepository.getDatabaseContext(DatabaseId.SYSTEM_DATABASE_ID))
                .isPresent();
        verify(system, never()).start();

        lifecycle.start();

        // then
        verify(system).start();
    }

    @Test
    void shutdownsSystemDbLast() throws Exception {
        // given
        var systemDatabaseStarter = databaseLifecycles.systemDatabaseStarter();
        systemDatabaseStarter.init();
        systemDatabaseStarter.start();
        databaseLifecycles.defaultDatabaseStarter().start();

        // when
        databaseLifecycles.allDatabaseShutdown().stop();

        // then
        InOrder inOrder = inOrder(system, neo4j);

        inOrder.verify(neo4j).stop();
        inOrder.verify(system).stop();
    }

    @Test
    void shutdownShouldRaiseErrors() throws Exception {
        // given
        var systemDatabaseStarter = databaseLifecycles.systemDatabaseStarter();
        systemDatabaseStarter.init();
        systemDatabaseStarter.start();
        databaseLifecycles.defaultDatabaseStarter().start();
        var context =
                databaseRepository.getDatabaseContext(DEFAULT_DATABASE_NAME).get();
        var message = "Oh noes...";

        // when
        when(context.isFailed()).thenReturn(true);
        when(context.failureCause()).thenReturn(new AssertionError(message));

        // then
        assertThatThrownBy(() -> databaseLifecycles.allDatabaseShutdown().stop())
                .isInstanceOf(DatabaseManagementException.class)
                .hasCauseInstanceOf(AssertionError.class)
                .hasRootCauseMessage(message);
    }

    @Test
    void shouldCreateAndStartDefault() throws Exception {
        databaseLifecycles.defaultDatabaseStarter().start();
        verify(neo4j).start();
        assertThat(databaseRepository.getDatabaseContext(DEFAULT_DATABASE_NAME)).isPresent();
    }

    @Test
    void theDefaultDatabaseIsOpenedAndStoppedOnceWhateverTheCaseOfItsSetting() throws Exception {
        // given the setting in another case than the name the system graph holds
        databaseLifecycles = new MultiDatabaseLifecycleService(
                multiDatabaseManager, databaseRepository, "Neo4j", NullLogProvider.getInstance());
        var systemDatabaseStarter = databaseLifecycles.systemDatabaseStarter();
        systemDatabaseStarter.init();
        systemDatabaseStarter.start();
        systemGraphLists(DEFAULT_DATABASE_NAME);

        // when
        databaseLifecycles.defaultDatabaseStarter().start();
        databaseLifecycles.allDatabaseStarter().start();
        databaseLifecycles.allDatabaseShutdown().stop();

        // then
        org.assertj.core.api.Assertions.assertThat(opened)
                .containsExactly(GraphDatabaseSettings.SYSTEM_DATABASE_NAME, DEFAULT_DATABASE_NAME);
        verify(neo4j, times(1)).start();
        verify(neo4j, times(1)).stop();
    }

    /** The committed system graph lists one online database of that name, besides the system database. */
    private void systemGraphLists(String databaseName) {
        var node = mock(org.neo4j.graphdb.Node.class);
        when(node.getProperty("name")).thenReturn(databaseName);
        when(node.getProperty("uuid")).thenReturn(UUID.randomUUID().toString());
        when(node.getProperty("status", "UNKNOWN")).thenReturn("online");
        var transaction = mock(org.neo4j.kernel.impl.coreapi.InternalTransaction.class);
        when(transaction.findNodes(org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.DATABASE_LABEL))
                .thenAnswer(call -> org.neo4j.internal.helpers.collection.Iterators.asResourceIterator(
                        java.util.List.of(node).iterator()));
        var facade = mock(org.neo4j.kernel.internal.GraphDatabaseAPI.class);
        when(facade.beginTx()).thenReturn(transaction);
        var systemContext = databaseRepository
                .getDatabaseContext(NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID)
                .orElseThrow();
        when(systemContext.databaseFacade()).thenReturn(facade);
    }

    private StandaloneDatabaseContext getContext(NamedDatabaseId namedDatabaseId) {
        opened.add(namedDatabaseId.name());
        context = mock(StandaloneDatabaseContext.class);
        Database db = null;

        if (namedDatabaseId.name().equals(GraphDatabaseSettings.SYSTEM_DATABASE_NAME)) {
            db = system;
        } else if (namedDatabaseId.name().equals(DEFAULT_DATABASE_NAME)) {
            db = neo4j;
        } else if (namedDatabaseId.name().equals(TEST_GDB1_NAME)) {
            db = testGdb1;
        } else if (namedDatabaseId.name().equals(TEST_GDB2_NAME)) {
            db = testGdb2;
        } else {
            throw new IllegalArgumentException("Not expected id " + namedDatabaseId);
        }

        when(context.database()).thenReturn(db);
        when(db.getNamedDatabaseId()).thenReturn(namedDatabaseId);

        return context;
    }

    private static class SimpleDatabaseIdRepository implements DatabaseIdRepository {
        private final NamedDatabaseId defaultId = DatabaseIdFactory.from(DEFAULT_DATABASE_NAME, UUID.randomUUID());

        private final NamedDatabaseId testGdb1Id = DatabaseIdFactory.from(TEST_GDB1_NAME, UUID.randomUUID());

        private final NamedDatabaseId testGdb2Id = DatabaseIdFactory.from(TEST_GDB2_NAME, UUID.randomUUID());
        private final Set<NamedDatabaseId> databaseIds =
                Set.of(NamedDatabaseId.NAMED_SYSTEM_DATABASE_ID, defaultId, testGdb1Id, testGdb2Id);

        @Override
        public Optional<NamedDatabaseId> getByName(NormalizedDatabaseName databaseName) {
            return databaseIds.stream()
                    .filter(id -> id.name().equals(databaseName.name()))
                    .findFirst();
        }

        @Override
        public Optional<NamedDatabaseId> getById(DatabaseId databaseId) {
            return databaseIds.stream()
                    .filter(id -> id.databaseId().equals(databaseId))
                    .findFirst();
        }

        @Override
        public Optional<NamedDatabaseId> getOwningDatabaseId(DatabaseId databaseId) {
            return getById(databaseId);
        }

        @Override
        public Optional<NamedDatabaseId> getByName(String databaseName) {
            // Normalises the name, as the kernel's repositories do.
            return getByName(new NormalizedDatabaseName(databaseName));
        }
    }
}
