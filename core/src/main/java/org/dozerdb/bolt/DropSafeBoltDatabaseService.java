/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.bolt;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.neo4j.bolt.dbapi.BoltGraphDatabaseManagementServiceSPI;
import org.neo4j.bolt.dbapi.BoltGraphDatabaseServiceSPI;
import org.neo4j.bolt.dbapi.BoltTransaction;
import org.neo4j.bolt.protocol.common.message.AccessMode;
import org.neo4j.bolt.protocol.common.message.request.connection.RoutingContext;
import org.neo4j.dbms.api.DatabaseNotFoundException;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.availability.UnavailableException;
import org.neo4j.kernel.database.DatabaseReference;
import org.neo4j.kernel.impl.query.QueryExecutionConfiguration;
import org.neo4j.memory.MemoryTracker;

/**
 * The database service that Bolt, the HTTP API and the Query API begin their transactions through, made safe
 * against a {@code DROP DATABASE} that commits while a transaction is being begun.
 *
 * <p>Bolt's transaction manager begins a transaction through a database handle and then asks the handle for the
 * database's reference, which looks the name up again. When the drop commits between the two, the lookup fails with
 * {@link DatabaseNotFoundException}; the client is told the database does not exist, but the transaction already
 * begun is never handed to anyone and stays open on the dropped database. The drop's stop then waits for it until
 * the shutdown timeouts give up. This handle rolls that transaction back before the same failure goes on, so the
 * client sees what it saw before and nothing is left open. ({@link BoltTransaction#close()} of the query router's
 * transactions does nothing; only {@link BoltTransaction#rollback()} ends them.)
 */
public final class DropSafeBoltDatabaseService implements BoltGraphDatabaseManagementServiceSPI {
    private final BoltGraphDatabaseManagementServiceSPI delegate;

    public DropSafeBoltDatabaseService(BoltGraphDatabaseManagementServiceSPI delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    @Override
    public BoltGraphDatabaseServiceSPI database(String databaseName, MemoryTracker memoryTracker)
            throws UnavailableException, DatabaseNotFoundException {
        return new Database(delegate.database(databaseName, memoryTracker));
    }

    /**
     * One handle per transaction the transaction manager creates, used by one thread: it remembers the transaction it
     * began until the reference has been looked up once.
     */
    private static final class Database implements BoltGraphDatabaseServiceSPI {
        private final BoltGraphDatabaseServiceSPI delegate;
        private BoltTransaction unclaimed;

        Database(BoltGraphDatabaseServiceSPI delegate) {
            this.delegate = delegate;
        }

        @Override
        public BoltTransaction beginTransaction(
                KernelTransaction.Type type,
                LoginContext loginContext,
                ClientConnectionInfo clientInfo,
                List<String> bookmarks,
                Duration txTimeout,
                AccessMode accessMode,
                Map<String, Object> txMetadata,
                RoutingContext routingContext,
                QueryExecutionConfiguration queryExecutionConfiguration) {
            var transaction = delegate.beginTransaction(
                    type,
                    loginContext,
                    clientInfo,
                    bookmarks,
                    txTimeout,
                    accessMode,
                    txMetadata,
                    routingContext,
                    queryExecutionConfiguration);
            unclaimed = transaction;
            return transaction;
        }

        @Override
        public DatabaseReference getDatabaseReference() {
            var transaction = unclaimed;
            unclaimed = null;
            try {
                return delegate.getDatabaseReference();
            } catch (RuntimeException failure) {
                if (transaction != null) {
                    try {
                        transaction.rollback();
                    } catch (Exception rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            }
        }
    }
}
