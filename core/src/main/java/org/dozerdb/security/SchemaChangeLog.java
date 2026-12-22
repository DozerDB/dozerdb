/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.security;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.TreeSet;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.event.TransactionData;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.api.txstate.TxStateHolder;
import org.neo4j.kernel.impl.api.KernelTransactionsFactory;
import org.neo4j.kernel.impl.api.TransactionsFactory;
import org.neo4j.kernel.impl.query.TransactionalContext;
import org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners;
import org.neo4j.kernel.internal.event.InternalTransactionEventListener;
import org.neo4j.kernel.internal.event.TxStateTransactionDataSnapshot;

/**
 * Writes a user's committed index and constraint changes to the security log. Composes with the authorization
 * transaction factory; no kernel implementation is replaced or copied, and nothing is checked or refused here.
 */
public final class SchemaChangeLog {
    private SchemaChangeLog() {}

    public static TransactionsFactory wrap(TransactionsFactory delegate, SecurityEvidenceLog log) {
        return new TransactionsFactory() {
            @Override
            public TransactionalContext.DatabaseMode mode() {
                return delegate.mode();
            }

            @Override
            public KernelTransactionsFactory kernelTransactionsFactory() {
                var factory = delegate.kernelTransactionsFactory();
                return (KernelTransactionsFactory) Proxy.newProxyInstance(
                        KernelTransactionsFactory.class.getClassLoader(),
                        new Class<?>[] {KernelTransactionsFactory.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("create"))
                                for (Object value : args)
                                    if (value instanceof DatabaseTransactionEventListeners listeners)
                                        listeners.registerTransactionEventListener(new SchemaChanges(log));
                            try {
                                return method.invoke(factory, args);
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
            }
        };
    }

    /** What a schema transaction hands from before its commit to after it. */
    private record Change(String resources, SecurityContext context, SecurityEvidenceLog.Correlation correlation) {}

    private static final class SchemaChanges extends InternalTransactionEventListener.Adapter<Change> {
        private final SecurityEvidenceLog log;

        SchemaChanges(SecurityEvidenceLog log) {
            this.log = log;
        }

        @Override
        public Change beforeCommit(
                TxStateTransactionDataSnapshot changes, KernelTransaction tx, GraphDatabaseService database) {
            try {
                var context = tx.securityContext();
                // The kernel's own schema work (start-up, token indexes) has no user and is no event.
                if (context.subject().executingUser().isEmpty()
                        || !(tx instanceof TxStateHolder holder)
                        || !holder.hasTxStateWithChanges()) return null;
                var state = holder.txState();
                if (state.indexChanges().isEmpty() && state.constraintsChanges().isEmpty()) return null;
                var resources = new TreeSet<String>();
                state.indexChanges().getAdded().forEach(index -> resources.add("create-index:" + index.getName()));
                state.indexChanges().getRemoved().forEach(index -> resources.add("drop-index:" + index.getName()));
                state.constraintsChanges()
                        .getAdded()
                        .forEach(constraint -> resources.add("create-constraint:" + constraint.getName()));
                state.constraintsChanges()
                        .getRemoved()
                        .forEach(constraint -> resources.add("drop-constraint:" + constraint.getName()));
                return new Change(
                        String.join(",", resources),
                        context,
                        SecurityEvidenceLog.Correlation.capture(tx, context.database()));
            } catch (RuntimeException unavailable) {
                // Describing the change for the log never fails the transaction.
                return null;
            }
        }

        @Override
        public void afterCommit(TransactionData data, Change change, GraphDatabaseService database) {
            if (change != null)
                log.action(
                        "SCHEMA_CHANGE",
                        change.resources(),
                        SecurityEvidenceLog.COMMITTED,
                        null,
                        change.context(),
                        change.correlation());
        }
    }
}
