/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.api;

import java.util.concurrent.atomic.AtomicReference;
import org.dozerdb.security.LeasedSecurityContext;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.dbms.DbmsRuntimeVersionProvider;
import org.neo4j.dbms.database.readonly.DatabaseReadOnlyChecker;
import org.neo4j.dbms.identity.ServerIdentity;
import org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.internal.id.IdController;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.internal.schema.SchemaState;
import org.neo4j.io.pagecache.context.CursorContextFactory;
import org.neo4j.kernel.KernelVersionProvider;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.api.TransactionTimeout;
import org.neo4j.kernel.api.procedure.GlobalProcedures;
import org.neo4j.kernel.api.procedure.ProcedureView;
import org.neo4j.kernel.availability.AvailabilityGuard;
import org.neo4j.kernel.database.DatabaseTracers;
import org.neo4j.kernel.database.NamedDatabaseId;
import org.neo4j.kernel.impl.api.chunk.TransactionRollbackProcess;
import org.neo4j.kernel.impl.api.index.IndexingService;
import org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore;
import org.neo4j.kernel.impl.api.state.ConstraintIndexCreator;
import org.neo4j.kernel.impl.api.txid.TransactionIdGenerator;
import org.neo4j.kernel.impl.constraints.ConstraintSemantics;
import org.neo4j.kernel.impl.factory.AccessCapabilityFactory;
import org.neo4j.kernel.impl.locking.LockManager;
import org.neo4j.kernel.impl.monitoring.TransactionMonitor;
import org.neo4j.kernel.impl.query.TransactionExecutionMonitor;
import org.neo4j.kernel.impl.query.TransactionalContext;
import org.neo4j.kernel.impl.transaction.log.TransactionCommitmentFactory;
import org.neo4j.kernel.impl.util.collection.CollectionsFactorySupplier;
import org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners;
import org.neo4j.logging.LogProvider;
import org.neo4j.memory.GlobalMemoryGroupTracker;
import org.neo4j.monitoring.DatabaseHealth;
import org.neo4j.resources.CpuClock;
import org.neo4j.storageengine.api.StorageEngine;
import org.neo4j.storageengine.api.TransactionIdStore;
import org.neo4j.storageengine.api.txstate.validation.TransactionValidatorFactory;
import org.neo4j.time.SystemNanoClock;
import org.neo4j.token.TokenHolders;
import org.neo4j.values.ElementIdMapper;

/**
 * Admission adapter of the 5.26 line: every pooled transaction is an {@link AuthorizedKernelTransaction}, whose
 * lease is registered when initialization and serial acquisition have completed, and a derived transaction is
 * kept inside its origin's deadline by its own timeout as well as by its lease. The construction, admission and
 * reset seams are opened by the generated lifecycle overlay of this pin; constructor forwarding follows the pinned
 * Community API.
 */
public final class AuthorizedKernelTransactions extends KernelTransactions {
    public static final TransactionsFactory FACTORY = new TransactionsFactory() {
        @Override
        public KernelTransactionsFactory kernelTransactionsFactory() {
            return AuthorizedKernelTransactions::new;
        }

        @Override
        public TransactionalContext.DatabaseMode mode() {
            return TransactionalContext.DatabaseMode.SINGLE;
        }
    };

    private final SystemNanoClock authorizationClock;

    public AuthorizedKernelTransactions(
            Config config,
            LockManager lockManager,
            ConstraintIndexCreator constraintIndexCreator,
            TransactionCommitProcess transactionCommitProcess,
            TransactionRollbackProcess rollbackProcess,
            DatabaseTransactionEventListeners eventListeners,
            TransactionMonitor transactionMonitor,
            AvailabilityGuard databaseAvailabilityGuard,
            StorageEngine storageEngine,
            GlobalProcedures globalProcedures,
            DbmsRuntimeVersionProvider dbmsRuntimeVersionProvider,
            TransactionIdStore transactionIdStore,
            KernelVersionProvider kernelVersionProvider,
            ServerIdentity serverIdentity,
            SystemNanoClock clock,
            AtomicReference<CpuClock> cpuClockRef,
            AccessCapabilityFactory accessCapabilityFactory,
            CursorContextFactory contextFactory,
            CollectionsFactorySupplier collectionsFactorySupplier,
            ConstraintSemantics constraintSemantics,
            SchemaState schemaState,
            TokenHolders tokenHolders,
            ElementIdMapper elementIdMapper,
            NamedDatabaseId namedDatabaseId,
            IndexingService indexingService,
            IndexStatisticsStore indexStatisticsStore,
            Dependencies databaseDependencies,
            DatabaseTracers tracers,
            LeaseService leaseService,
            GlobalMemoryGroupTracker transactionsMemoryPool,
            DatabaseReadOnlyChecker readOnlyDatabaseChecker,
            TransactionExecutionMonitor transactionExecutionMonitor,
            IdController.IdFreeCondition externalIdReuseCondition,
            TransactionCommitmentFactory commitmentFactory,
            TransactionIdSequence transactionIdSequence,
            TransactionIdGenerator transactionIdGenerator,
            DatabaseHealth databaseHealth,
            TransactionValidatorFactory transactionValidatorFactory,
            LogProvider internalLogProvider,
            TopologyGraphDbmsModel.HostedOnMode mode) {
        super(
                config,
                lockManager,
                constraintIndexCreator,
                transactionCommitProcess,
                rollbackProcess,
                eventListeners,
                transactionMonitor,
                databaseAvailabilityGuard,
                storageEngine,
                globalProcedures,
                dbmsRuntimeVersionProvider,
                transactionIdStore,
                kernelVersionProvider,
                serverIdentity,
                clock,
                cpuClockRef,
                accessCapabilityFactory,
                contextFactory,
                collectionsFactorySupplier,
                constraintSemantics,
                schemaState,
                tokenHolders,
                elementIdMapper,
                namedDatabaseId,
                indexingService,
                indexStatisticsStore,
                databaseDependencies,
                tracers,
                leaseService,
                transactionsMemoryPool,
                readOnlyDatabaseChecker,
                transactionExecutionMonitor,
                externalIdReuseCondition,
                commitmentFactory,
                transactionIdSequence,
                transactionIdGenerator,
                databaseHealth,
                transactionValidatorFactory,
                internalLogProvider,
                mode);
        this.authorizationClock = clock;
    }

    @Override
    protected KernelTransaction newKernelTransaction(
            KernelTransaction.Type type,
            ClientConnectionInfo clientInfo,
            TransactionTimeout timeout,
            SecurityContext securityContext,
            ProcedureView procedureView) {
        // Whichever provider admitted the origin: the bound belongs to the admission, not to a kind of credential.
        if (securityContext instanceof LeasedSecurityContext leased && leased.origin() != null) {
            long origin = leased.origin().deadlineNanos();
            if (origin != Long.MAX_VALUE) {
                long requested = timeout.timeoutNanos();
                boolean bounded = requested > 0 && requested < Long.MAX_VALUE;
                long remaining = origin - authorizationClock.nanos();
                // A derived transaction is admitted inside its origin's bound or not at all.
                if (remaining <= 0) {
                    throw AuthorizationViolationException.permissionDeniedUnauthorized();
                }
                // The lease checks the bound at every operation; the shortened timeout also lets the
                // transaction monitor end a derived transaction that is waiting when the bound passes.
                if (!bounded || remaining < requested) {
                    timeout = new TransactionTimeout(remaining, timeout.status());
                }
            }
        }
        return super.newKernelTransaction(type, clientInfo, timeout, securityContext, procedureView);
    }

    /**
     * Client result streams of an admitted transaction pass through its result release gate. The Core API
     * {@code ResultSubscriber} is in-process and keeps its materialization semantics; the kernel's own
     * per-operation lease checks still govern it.
     */
    public static org.neo4j.kernel.impl.query.QuerySubscriber releaseGate(
            TransactionalContext context, org.neo4j.kernel.impl.query.QuerySubscriber subscriber) {
        if (subscriber instanceof org.neo4j.cypher.internal.javacompat.ResultSubscriber) return subscriber;
        return context.kernelTransaction() instanceof AuthorizedKernelTransaction admitted
                ? admitted.releaseGate(context, subscriber)
                : subscriber;
    }

    @Override
    protected void transactionInitialized(KernelTransaction transaction) {
        ((AuthorizedKernelTransaction) transaction).completeAdmission();
    }

    @Override
    protected KernelTransactionImplementation lifecycleTransaction(
            org.neo4j.configuration.Config config,
            org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners eventListeners,
            org.neo4j.kernel.impl.api.state.ConstraintIndexCreator constraintIndexCreator,
            TransactionCommitProcess commitProcess,
            org.neo4j.kernel.impl.api.chunk.TransactionRollbackProcess rollbackProcess,
            org.neo4j.kernel.impl.monitoring.TransactionMonitor transactionMonitor,
            org.neo4j.collection.pool.Pool<KernelTransactionImplementation> pool,
            org.neo4j.time.SystemNanoClock clock,
            java.util.concurrent.atomic.AtomicReference<org.neo4j.resources.CpuClock> cpuClock,
            org.neo4j.kernel.database.DatabaseTracers tracers,
            org.neo4j.storageengine.api.StorageEngine storageEngine,
            org.neo4j.kernel.impl.factory.AccessCapabilityFactory accessCapability,
            org.neo4j.io.pagecache.context.CursorContextFactory cursorContextFactory,
            org.neo4j.kernel.impl.util.collection.CollectionsFactorySupplier collectionsFactory,
            org.neo4j.kernel.impl.constraints.ConstraintSemantics constraintSemantics,
            org.neo4j.internal.schema.SchemaState schemaState,
            org.neo4j.token.TokenHolders tokenHolders,
            org.neo4j.values.ElementIdMapper elementIdMapper,
            org.neo4j.kernel.impl.api.index.IndexingService indexingService,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore indexStatistics,
            org.neo4j.collection.Dependencies dependencies,
            org.neo4j.kernel.database.NamedDatabaseId databaseId,
            LeaseService leaseService,
            org.neo4j.memory.ScopedMemoryPool memoryPool,
            org.neo4j.dbms.database.readonly.DatabaseReadOnlyChecker readOnlyChecker,
            org.neo4j.kernel.impl.query.TransactionExecutionMonitor executionMonitor,
            org.neo4j.internal.kernel.api.security.AbstractSecurityLog securityLog,
            org.neo4j.kernel.impl.locking.LockManager lockManager,
            org.neo4j.kernel.impl.transaction.log.TransactionCommitmentFactory commitmentFactory,
            KernelTransactions transactions,
            org.neo4j.kernel.impl.api.txid.TransactionIdGenerator transactionIdGenerator,
            org.neo4j.dbms.DbmsRuntimeVersionProvider runtimeVersion,
            org.neo4j.kernel.KernelVersionProvider kernelVersion,
            org.neo4j.dbms.identity.ServerIdentity serverIdentity,
            org.neo4j.storageengine.api.enrichment.ApplyEnrichmentStrategy enrichmentStrategy,
            org.neo4j.storageengine.api.txstate.TransactionStateBehaviour transactionStateBehaviour,
            org.neo4j.monitoring.DatabaseHealth health,
            org.neo4j.logging.LogProvider logProvider,
            org.neo4j.storageengine.api.txstate.validation.TransactionValidatorFactory validatorFactory,
            org.neo4j.kernel.impl.api.transaction.serial.DatabaseSerialGuard serialGuard,
            boolean multiVersioned,
            org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.HostedOnMode mode) {
        return new AuthorizedKernelTransaction(
                config,
                eventListeners,
                constraintIndexCreator,
                commitProcess,
                rollbackProcess,
                transactionMonitor,
                pool,
                clock,
                cpuClock,
                tracers,
                storageEngine,
                accessCapability,
                cursorContextFactory,
                collectionsFactory,
                constraintSemantics,
                schemaState,
                tokenHolders,
                elementIdMapper,
                indexingService,
                indexStatistics,
                dependencies,
                databaseId,
                leaseService,
                memoryPool,
                readOnlyChecker,
                executionMonitor,
                securityLog,
                lockManager,
                commitmentFactory,
                transactions,
                transactionIdGenerator,
                runtimeVersion,
                kernelVersion,
                serverIdentity,
                enrichmentStrategy,
                transactionStateBehaviour,
                health,
                logProvider,
                validatorFactory,
                serialGuard,
                multiVersioned,
                mode);
    }
}
