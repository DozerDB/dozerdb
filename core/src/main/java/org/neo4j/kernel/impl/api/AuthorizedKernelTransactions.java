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

/** Explicit calendar factory adapter; constructor forwarding follows the pinned Community API. */
public final class AuthorizedKernelTransactions extends KernelTransactions {
    public static final TransactionsFactory FACTORY = new TransactionsFactory() {
        public KernelTransactionsFactory kernelTransactionsFactory() {
            return AuthorizedKernelTransactions::new;
        }

        public org.neo4j.kernel.impl.query.TransactionalContext.DatabaseMode mode() {
            return org.neo4j.kernel.impl.query.TransactionalContext.DatabaseMode.SINGLE;
        }
    };

    public AuthorizedKernelTransactions(
            org.neo4j.configuration.Config config,
            org.neo4j.kernel.impl.locking.LockManager lockManager,
            org.neo4j.kernel.impl.api.state.ConstraintIndexCreator constraintIndexCreator,
            org.neo4j.kernel.impl.api.TransactionCommitProcess commitProcess,
            org.neo4j.kernel.impl.api.chunk.TransactionRollbackProcess rollbackProcess,
            org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners eventListeners,
            org.neo4j.kernel.impl.monitoring.TransactionMonitor transactionMonitor,
            org.neo4j.kernel.availability.AvailabilityGuard availabilityGuard,
            org.neo4j.storageengine.api.StorageEngine storageEngine,
            org.neo4j.kernel.api.procedure.GlobalProcedures procedures,
            org.neo4j.dbms.DbmsRuntimeVersionProvider runtimeVersion,
            org.neo4j.storageengine.api.TransactionIdStore transactionIdStore,
            org.neo4j.kernel.KernelVersionProvider kernelVersion,
            org.neo4j.dbms.identity.ServerIdentity serverIdentity,
            org.neo4j.time.SystemNanoClock clock,
            java.util.concurrent.atomic.AtomicReference<org.neo4j.resources.CpuClock> cpuClock,
            org.neo4j.kernel.impl.factory.AccessCapabilityFactory accessCapability,
            org.neo4j.io.pagecache.context.CursorContextFactory cursorContextFactory,
            org.neo4j.kernel.impl.constraints.ConstraintSemantics constraintSemantics,
            org.neo4j.internal.schema.SchemaState schemaState,
            org.neo4j.token.TokenHolders tokenHolders,
            org.neo4j.values.ElementIdMapper elementIdMapper,
            org.neo4j.kernel.database.NamedDatabaseId databaseId,
            org.neo4j.kernel.impl.api.index.IndexingService indexingService,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore indexStatistics,
            org.neo4j.collection.Dependencies dependencies,
            org.neo4j.kernel.database.DatabaseTracers tracers,
            org.neo4j.kernel.impl.api.LeaseService leaseService,
            org.neo4j.memory.ScopedMemoryPool memoryPool,
            org.neo4j.dbms.database.readonly.DatabaseReadOnlyChecker readOnlyChecker,
            org.neo4j.kernel.impl.query.TransactionExecutionMonitor executionMonitor,
            org.neo4j.internal.id.IdController.IdFreeCondition reuseCondition,
            org.neo4j.wal.TransactionCommitmentFactory commitmentFactory,
            org.neo4j.kernel.impl.api.TransactionIdSequence sequence,
            org.neo4j.kernel.impl.api.txid.TransactionIdGenerator transactionIdGenerator,
            org.neo4j.monitoring.DatabaseHealth health,
            org.neo4j.storageengine.api.txstate.validation.TransactionValidatorFactory validatorFactory,
            org.neo4j.monitoring.ExceptionHandlerService exceptionHandler,
            org.neo4j.logging.InternalLogProvider logProvider,
            org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.HostedOnMode mode,
            org.neo4j.kernel.database.DatabaseMonitors monitors,
            org.neo4j.kernel.impl.api.RaftUpgradeBarrier upgradeBarrier,
            org.neo4j.scheduler.JobScheduler scheduler) {
        super(
                config,
                lockManager,
                constraintIndexCreator,
                commitProcess,
                rollbackProcess,
                eventListeners,
                transactionMonitor,
                availabilityGuard,
                storageEngine,
                procedures,
                runtimeVersion,
                transactionIdStore,
                kernelVersion,
                serverIdentity,
                clock,
                cpuClock,
                accessCapability,
                cursorContextFactory,
                constraintSemantics,
                schemaState,
                tokenHolders,
                elementIdMapper,
                databaseId,
                indexingService,
                indexStatistics,
                dependencies,
                tracers,
                leaseService,
                memoryPool,
                readOnlyChecker,
                executionMonitor,
                reuseCondition,
                commitmentFactory,
                sequence,
                transactionIdGenerator,
                health,
                validatorFactory,
                exceptionHandler,
                logProvider,
                mode,
                monitors,
                upgradeBarrier,
                scheduler);
    }

    /**
     * Client result streams of an admitted transaction pass through its result release gate. The Core API
     * {@code ResultSubscriber} is in-process and keeps its materialization semantics; the kernel's own
     * per-operation lease checks still govern it.
     */
    public static org.neo4j.kernel.impl.query.QuerySubscriber releaseGate(
            org.neo4j.kernel.impl.query.TransactionalContext context,
            org.neo4j.kernel.impl.query.QuerySubscriber subscriber) {
        if (subscriber instanceof org.neo4j.cypher.internal.javacompat.ResultSubscriber) return subscriber;
        return context.kernelTransaction() instanceof AuthorizedKernelTransaction admitted
                ? admitted.releaseGate(context, subscriber)
                : subscriber;
    }

    @Override
    protected void transactionInitialized(org.neo4j.kernel.api.KernelTransaction transaction) {
        ((AuthorizedKernelTransaction) transaction).completeAdmission();
    }

    @Override
    protected KernelTransactionImplementationFactory ktiFactory() {
        return AuthorizedKernelTransaction::new;
    }
}
