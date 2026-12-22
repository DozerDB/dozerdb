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

import org.dozerdb.security.AuthorizationLease;
import org.dozerdb.security.LeasedSecurityContext;
import org.neo4j.internal.kernel.api.security.SecurityContext;

/** Per-borrower security lifetime; no mutable access mode or approximate active-transaction scan. */
final class AuthorizedKernelTransaction extends KernelTransactionImplementation
        implements org.dozerdb.security.SecurityEvidenceLog.QuerySource {
    private AuthorizationLease authorizationLease;
    /**
     * A lease and the context it was admitted with, as one value. A security log line takes both from one
     * admission, never from the fields of this pooled object, so it cannot name another borrower: not when it is
     * written on the thread of a policy change or of the transaction monitor, and not after a reset.
     */
    private record Admission(AuthorizationLease lease, SecurityContext context) {
        String transactionId() {
            return context.database() + "-transaction-" + lease.transactionSequence();
        }
    }

    /** Published for the threads that terminate this transaction; the borrower's own thread writes it. */
    private volatile Admission admission;

    private AuthorizationLease.CommitPermit commitPermit;
    private final ThreadLocal<TokenOperation> tokenOperation = new ThreadLocal<>();

    private final class TokenOperation {
        final AuthorizationLease lease;
        final long sequence;
        final java.util.UUID database;
        final String operation;
        final java.util.List<String> names;
        boolean attempted;
        AuthorizationLease.EffectPermit permit;

        TokenOperation(AuthorizationLease lease, String operation, java.util.List<String> names) {
            this.lease = lease;
            this.sequence = getTransactionSequenceNumber();
            this.database = getDatabaseId();
            this.operation = operation;
            this.names = names;
        }

        void assertOwner() {
            if (authorizationLease != lease
                    || sequence != getTransactionSequenceNumber()
                    || !database.equals(getDatabaseId()))
                throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
        }
    }

    @Override
    public org.neo4j.internal.kernel.api.TokenWrite tokenWrite() {
        return tokenView(org.neo4j.internal.kernel.api.TokenWrite.class, super.tokenWrite());
    }

    @Override
    public org.neo4j.internal.kernel.api.Token token() {
        return tokenView(org.neo4j.internal.kernel.api.Token.class, super.token());
    }

    private <T> T tokenView(Class<T> type, T delegate) {
        var captured = authorizationLease;
        if (captured == null) return delegate;
        long sequence = getTransactionSequenceNumber();
        var database = getDatabaseId();
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "Origin-bound token view";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == arguments[0];
                            default -> throw new IllegalStateException("Unexpected token view object method");
                        };
                    }
                    captured.assertValid();
                    if (authorizationLease != captured
                            || sequence != getTransactionSequenceNumber()
                            || !database.equals(getDatabaseId()))
                        throw org.neo4j.graphdb.security.AuthorizationViolationException.permissionDeniedUnauthorized();
                    boolean creates = java.util.Set.of(
                                    "labelGetOrCreateForName",
                                    "labelGetOrCreateForNames",
                                    "propertyKeyGetOrCreateForName",
                                    "propertyKeyGetOrCreateForNames",
                                    "relationshipTypeGetOrCreateForName",
                                    "relationshipTypeGetOrCreateForNames")
                            .contains(method.getName());
                    Object[] supplied = arguments;
                    TokenOperation scoped = null;
                    if (creates) {
                        if (tokenOperation.get() != null)
                            throw new IllegalStateException("Token operation scope cannot be reused");
                        supplied = arguments.clone();
                        java.util.List<String> names;
                        if (supplied[0] instanceof String[] many) {
                            var copy = many.clone();
                            supplied[0] = copy;
                            names = java.util.Collections.unmodifiableList(java.util.Arrays.asList(copy));
                        } else names = java.util.Collections.singletonList((String) supplied[0]);
                        scoped = new TokenOperation(captured, method.getName(), names);
                        tokenOperation.set(scoped);
                    }
                    try {
                        var result = method.invoke(delegate, supplied);
                        if (scoped != null && scoped.permit != null) captured.independentEffectCompleted();
                        return result;
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        if (scoped != null && scoped.permit != null) throw captured.commitFailure(failure.getCause());
                        throw failure.getCause();
                    } finally {
                        if (creates) tokenOperation.remove();
                        if (scoped != null && scoped.permit != null) scoped.permit.close();
                    }
                }));
    }

    @Override
    public void ensureValid() throws LeaseException {
        super.ensureValid();
        var operation = tokenOperation.get();
        if (operation != null) {
            operation.assertOwner();
            if (operation.attempted)
                throw new IllegalStateException("Token operation permission can be consumed only once");
            operation.attempted = true;
            authorizationLifecycle.beforeTokenPermission(operation.lease);
            operation.assertOwner();
            operation.permit = operation.lease.acquireNamePermit();
            authorizationLifecycle.tokenPermitted(operation.lease);
        }
    }

    private final org.dozerdb.security.AuthorizationLifecycle authorizationLifecycle;
    private final org.dozerdb.security.SecurityEvidenceLog evidenceLog;
    private final org.neo4j.time.SystemNanoClock authorizationClock;
    private final org.neo4j.token.TokenHolders workerTokenHolders;
    private final org.neo4j.kernel.KernelVersionProvider workerKernelVersion;

    AuthorizedKernelTransaction(
            org.neo4j.configuration.Config config,
            org.neo4j.kernel.internal.event.DatabaseTransactionEventListeners eventListeners,
            org.neo4j.kernel.impl.api.state.ConstraintIndexCreator constraintIndexCreator,
            org.neo4j.kernel.impl.api.TransactionCommitProcess commitProcess,
            org.neo4j.kernel.impl.api.chunk.TransactionRollbackProcess rollbackProcess,
            org.neo4j.kernel.impl.monitoring.TransactionMonitor transactionMonitor,
            org.neo4j.collection.pool.Pool<org.neo4j.kernel.impl.api.KernelTransactionImplementation> pool,
            org.neo4j.time.SystemNanoClock clock,
            java.util.concurrent.atomic.AtomicReference<org.neo4j.resources.CpuClock> cpuClock,
            org.neo4j.kernel.database.DatabaseTracers tracers,
            org.neo4j.storageengine.api.StorageEngine storageEngine,
            org.neo4j.kernel.impl.factory.AccessCapabilityFactory accessCapability,
            org.neo4j.io.pagecache.context.CursorContextFactory cursorContextFactory,
            org.neo4j.collection.factory.CollectionsFactory collectionsFactory,
            org.neo4j.kernel.impl.constraints.ConstraintSemantics constraintSemantics,
            org.neo4j.internal.schema.SchemaState schemaState,
            org.neo4j.token.TokenHolders tokenHolders,
            org.neo4j.values.ElementIdMapper elementIdMapper,
            org.neo4j.kernel.impl.api.index.IndexingService indexingService,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore indexStatistics,
            org.neo4j.collection.Dependencies dependencies,
            org.neo4j.kernel.database.NamedDatabaseId databaseId,
            org.neo4j.kernel.impl.api.LeaseService leaseService,
            org.neo4j.memory.ScopedMemoryPool memoryPool,
            org.neo4j.dbms.database.readonly.DatabaseReadOnlyChecker readOnlyChecker,
            org.neo4j.kernel.impl.query.TransactionExecutionMonitor executionMonitor,
            org.neo4j.internal.kernel.api.security.AbstractSecurityLog securityLog,
            org.neo4j.kernel.impl.locking.LockManager lockManager,
            org.neo4j.wal.TransactionCommitmentFactory commitmentFactory,
            org.neo4j.kernel.impl.api.KernelTransactions transactions,
            org.neo4j.kernel.impl.api.txid.TransactionIdGenerator transactionIdGenerator,
            org.neo4j.dbms.DbmsRuntimeVersionProvider runtimeVersion,
            org.neo4j.kernel.KernelVersionProvider kernelVersion,
            org.neo4j.dbms.identity.ServerIdentity serverIdentity,
            org.neo4j.storageengine.api.enrichment.ApplyEnrichmentStrategy enrichmentStrategy,
            org.neo4j.storageengine.api.txstate.TransactionStateBehaviour transactionStateBehaviour,
            org.neo4j.monitoring.DatabaseHealth health,
            org.neo4j.logging.InternalLogProvider logProvider,
            org.neo4j.storageengine.api.txstate.validation.TransactionValidatorFactory validatorFactory,
            org.neo4j.kernel.impl.api.transaction.serial.DatabaseSerialGuard serialGuard,
            org.neo4j.kernel.impl.api.RaftUpgradeBarrier upgradeBarrier,
            boolean multiVersioned,
            org.neo4j.monitoring.ExceptionHandlerService exceptionHandler,
            org.neo4j.dbms.systemgraph.TopologyGraphDbmsModel.HostedOnMode mode,
            org.neo4j.kernel.availability.AvailabilityGuard availabilityGuard,
            org.neo4j.scheduler.JobScheduler scheduler) {
        super(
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
                upgradeBarrier,
                multiVersioned,
                exceptionHandler,
                mode,
                availabilityGuard,
                scheduler);
        this.workerTokenHolders = tokenHolders;
        this.workerKernelVersion = kernelVersion;
        this.authorizationClock = clock;
        this.authorizationLifecycle = dependencies.containsDependency(org.dozerdb.security.AuthorizationLifecycle.class)
                ? dependencies.resolveDependency(org.dozerdb.security.AuthorizationLifecycle.class)
                : org.dozerdb.security.AuthorizationLifecycle.NONE;
        this.evidenceLog = dependencies.containsDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                ? dependencies.resolveDependency(org.dozerdb.security.SecurityEvidenceLog.class)
                : org.dozerdb.security.SecurityEvidenceLog.NONE;
    }

    @Override
    public KernelTransactionImplementation initialize(
            long lastCommitted,
            Type type,
            SecurityContext context,
            org.neo4j.kernel.api.TransactionTimeout timeout,
            long sequence,
            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo connection,
            org.neo4j.kernel.api.procedure.ProcedureView procedures,
            long startTime) {
        if (context instanceof LeasedSecurityContext leasedContext) {
            long duration = timeout.timeoutNanos();
            long now = authorizationClock.nanos();
            // A derived transaction has what is left of its origin's bound, whichever provider admitted the origin
            // and also when it asks for more or for no timeout. The lease checks that bound at every operation;
            // the shortened timeout lets the transaction monitor end a derived transaction that is idle or waiting
            // when the bound passes. A transaction that is not derived has no origin yet and keeps its timeout.
            var origin = leasedContext.origin();
            if (origin != null && origin.deadlineNanos() != Long.MAX_VALUE) {
                long left = Math.max(1, origin.deadlineNanos() - now);
                if (duration <= 0 || duration == Long.MAX_VALUE || left < duration) {
                    duration = left;
                    timeout = new org.neo4j.kernel.api.TransactionTimeout(left, timeout.status());
                }
            }
            long deadline = Long.MAX_VALUE;
            if (duration > 0 && duration < Long.MAX_VALUE) {
                long elapsedMillis = Math.max(0, authorizationClock.millis() - startTime);
                long elapsedNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(elapsedMillis);
                long remaining = Math.max(0, duration - Math.min(duration, elapsedNanos));
                deadline = now > Long.MAX_VALUE - remaining ? Long.MAX_VALUE : now + remaining;
            }
            context = leasedContext.forTransaction(
                    getDatabaseId(),
                    sequence,
                    () -> markForTermination(
                            sequence, org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired),
                    deadline,
                    authorizationClock::nanos);
            if (!(context instanceof LeasedSecurityContext admitted) || admitted.lease() == null)
                throw new IllegalStateException("Transaction derivation did not preserve its authorization lease");
            authorizationLease = admitted.lease();
            admission = new Admission(authorizationLease, context);
            authorizationLifecycle.initializing(authorizationLease);
            // The transaction monitor ends running work at the admitting credential's deadline as token-expired,
            // not only the next operation. The configured timeout still applies when it is earlier.
            long credentialRemaining = authorizationLease.credentialRemainingNanos();
            if (credentialRemaining != Long.MAX_VALUE
                    && (duration <= 0 || duration == Long.MAX_VALUE || credentialRemaining < duration))
                timeout = new org.neo4j.kernel.api.TransactionTimeout(
                        Math.max(1, credentialRemaining), org.neo4j.kernel.api.exceptions.Status.Security.TokenExpired);
        }
        super.initialize(lastCommitted, type, context, timeout, sequence, connection, procedures, startTime);
        if (context instanceof LeasedSecurityContext leasedContext) {
            authorizationLifecycle.initialized(authorizationLease);
        }
        return this;
    }

    /** Binds a client result stream to this borrower's admitted lease at statement start. */
    org.neo4j.kernel.impl.query.QuerySubscriber releaseGate(
            org.neo4j.kernel.impl.query.TransactionalContext statement,
            org.neo4j.kernel.impl.query.QuerySubscriber subscriber) {
        var admitted = admission;
        if (admitted == null) return subscriber;
        String captured = "unknown";
        try {
            captured = "query-" + statement.executingQuery().id();
        } catch (RuntimeException unavailable) {
            // The transaction number is still known.
        }
        String query = captured;
        var lease = admitted.lease();
        // The result is refused on a later request; the admission and the query are the ones known now.
        return org.dozerdb.security.ResultRelease.gate(lease, authorizationLifecycle, subscriber, pending -> {
            // As at the other sites, a lease with no recorded end has no line.
            String reason = pending ? AuthorizationLease.POLICY_CHANGE_PENDING : lease.endReason();
            if (reason != null) line(admitted, "RESULT_RELEASE", reason, query);
        });
    }

    @Override
    public String executingQueryId() {
        return executingQuery().map(query -> "query-" + query.id()).orElse("unknown");
    }

    /**
     * The security log line of a transaction whose authorization ended: {@code TRANSACTION_TERMINATED} when this
     * server terminated it for that reason, or the first request its lease refused. The lease allows one line for
     * each reason, whichever site and thread comes first; a line that cannot be written never fails the refusal.
     * The outcome is {@code REFUSED} at every site, the termination included: what the transaction still had to
     * do is refused, and one alert rule on the outcome and the reason covers all of them.
     */
    private void line(Admission admitted, String action, String reason, String query) {
        if (!admitted.lease().firstLine(reason)) return;
        try {
            var context = admitted.context();
            evidenceLog.action(
                    action,
                    "database:" + context.database(),
                    org.dozerdb.security.SecurityEvidenceLog.REFUSED,
                    reason,
                    context,
                    new org.dozerdb.security.SecurityEvidenceLog.Correlation(admitted.transactionId(), query));
        } catch (RuntimeException unwritten) {
            // The log notes its own failures; a context that cannot be read is no reason to fail either.
        }
    }

    /** Whether {@code failure} tells the client that its authorization ended, rather than anything else. */
    private static boolean authorizationEnded(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause())
            if (failure instanceof org.neo4j.kernel.api.exceptions.Status.HasStatus known
                    && (known.status() == org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized
                            || known.status() == org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired
                            || known.status() == org.neo4j.kernel.api.exceptions.Status.Security.TokenExpired))
                return true;
        return false;
    }

    /**
     * A statement starts by acquiring this. One that is refused here because the authorization ended did not
     * start. Its transaction has one line: this one, unless the server terminated the transaction and wrote the
     * line then. (After a termination the host usually refuses the client's request before it asks here.)
     *
     * <p>A statement that the lease refuses because a policy change ended it, before the host's termination has
     * arrived, is answered as that termination answers it afterwards. Every statement acquisition is answered so,
     * a server-side caller's too; only a statement's start is: a kernel read, a mode request and a result release
     * of work already started stay unauthorized.
     */
    @Override
    public KernelStatement acquireStatement() {
        try {
            return super.acquireStatement();
        } catch (RuntimeException refused) {
            var admitted = admission;
            // The failed check recorded the end in the lease; nothing is probed, so nothing is recorded here.
            String reason = admitted == null ? null : admitted.lease().endReason();
            if (reason != null && authorizationEnded(refused)) line(admitted, "STATEMENT", reason, executingQueryId());
            throw admitted == null ? refused : admitted.lease().statementFailure(refused);
        }
    }

    void completeAdmission() {
        var lease = authorizationLease;
        if (lease != null) lease.register();
    }

    @Override
    boolean markForTermination(long expectedSequence, org.neo4j.kernel.api.exceptions.Status reason) {
        // Read once, before anything else: a statement that sees the termination mark can roll back and reset this
        // pooled object before the termination returns here, and the line is still written from this value.
        var admitted = admission;
        var lease = admitted == null ? null : admitted.lease();
        boolean policy = reason == org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired;
        boolean credential = reason == org.neo4j.kernel.api.exceptions.Status.Security.TokenExpired;
        // A timeout, an operator's termination and every other reason are the host's: they have no line here.
        if (lease == null || !(policy || credential)) return super.markForTermination(expectedSequence, reason);
        // This runs on the thread of the policy change or of the transaction monitor, and this object is pooled.
        // The query is read before the termination and used only if the termination then succeeds for
        // expectedSequence: sequence numbers are not reused, so it was that transaction's query.
        String query = "unknown";
        try {
            query = executingQueryId();
        } catch (RuntimeException unavailable) {
            // Naming the query never stands in the way of the termination.
        }
        java.util.function.BooleanSupplier signal = () -> super.markForTermination(expectedSequence, reason);
        if (policy) authorizationLifecycle.beforePolicyTerminationSignal(lease);
        boolean terminated = policy
                ? lease.cancelForPolicyPublication(expectedSequence, signal)
                : lease.cancelForCredentialExpiry(expectedSequence, signal);
        // The lease refused every other sequence and a retired lease, so the admission that holds it is the one of
        // the transaction that was terminated.
        if (terminated) line(admitted, "TRANSACTION_TERMINATED", AuthorizationLease.AUTHORIZATION_ENDED, query);
        return terminated;
    }

    @Override
    public void assertOpen() {
        super.assertOpen();
        var lease = authorizationLease;
        if (lease != null) lease.assertValid();
    }

    @Override
    protected void beforeIrreversibleCommit() {
        var lease = authorizationLease;
        if (lease != null) {
            authorizationLifecycle.beforeCommitPermission(lease);
            commitPermit = lease.acquireCommitPermit(hasTxStateWithChanges());
            authorizationLifecycle.commitPermitted(lease);
        }
    }

    @Override
    public long commit(org.neo4j.kernel.api.KernelTransaction.Monitor monitor)
            throws org.neo4j.internal.kernel.api.exceptions.TransactionFailureException {
        var captured = authorizationLease;
        // Who commits is captured now: a failed commit resets this pooled object before it returns here.
        var admitted = admission;
        var running = admitted == null ? null : executingQuery();
        try {
            return super.commit(monitor);
        } catch (org.neo4j.internal.kernel.api.exceptions.TransactionFailureException | RuntimeException failure) {
            // A commit that the lease refused because the authorization ended has its line, also when the end
            // came after the commit was asked for. The lease recorded its end when it refused; a reset records
            // none, so nothing is probed here and nothing recorded.
            // A commit that began storage or returned was not refused, whatever failed afterwards: it has no line.
            String reason = admitted == null || admitted.lease().commitReachedStorage()
                    ? null
                    : admitted.lease().endReason();
            if (reason != null && authorizationEnded(failure))
                line(
                        admitted,
                        "COMMIT",
                        reason,
                        running.map(query -> "query-" + query.id()).orElse("unknown"));
            if (captured != null) throw captured.commitFailure(failure, workerTokenHolders);
            throw failure;
        }
    }

    @Override
    protected void irreversibleCommitCompleted(long result) {
        var permit = commitPermit;
        if (permit != null) permit.committed(result == org.neo4j.kernel.api.KernelTransaction.READ_ONLY_ID);
    }

    /**
     * The commit process is entered with a live final permission, and is given an event that tells the permit when
     * the append to the transaction log begins. Before that, Neo4j can still refuse the commit with nothing
     * written (a read-only database, store space that cannot be preallocated): such a commit had no effect.
     */
    @Override
    protected org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent beforeStorageCommit(
            org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent writeEvent) {
        if (authorizationLease == null) return writeEvent;
        var permit = commitPermit;
        if (permit == null) throw new IllegalStateException("Storage commit requires its originating final permission");
        permit.assertEntered();
        return new LogAppendMark(writeEvent, permit);
    }

    /** The host's commit event, unchanged, with the permit told as the log append begins. */
    private static final class LogAppendMark
            implements org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent {
        private final org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent event;
        private final org.dozerdb.security.AuthorizationLease.CommitPermit permit;

        LogAppendMark(
                org.neo4j.kernel.impl.transaction.tracing.TransactionWriteEvent event,
                org.dozerdb.security.AuthorizationLease.CommitPermit permit) {
            this.event = event;
            this.permit = permit;
        }

        @Override
        public void close() {
            event.close();
        }

        @Override
        public org.neo4j.wal.LogAppendEvent beginLogAppend() {
            // First: whatever fails from here on, the log may hold the transaction.
            permit.storageStarted();
            return event.beginLogAppend();
        }

        @Override
        public org.neo4j.kernel.impl.transaction.tracing.StoreApplyEvent beginStoreApply() {
            return event.beginStoreApply();
        }

        @Override
        public void chunkAppended(
                int chunkNumber, long transactionSequenceNumber, long transactionId, long appendIndex) {
            event.chunkAppended(chunkNumber, transactionSequenceNumber, transactionId, appendIndex);
        }
    }

    @Override
    protected void reset() {
        var permit = commitPermit;
        commitPermit = null;
        if (permit != null) permit.close();
        var lease = authorizationLease;
        authorizationLease = null;
        admission = null;
        if (lease != null) lease.retire();
        super.reset();
    }

    @Override
    public org.neo4j.kernel.api.ExecutionContext createExecutionContext(
            org.neo4j.memory.HeapEstimatorCacheConfig cache) {
        assertOpen();
        return super.createExecutionContext(cache);
    }

    @Override
    public org.neo4j.kernel.api.ExecutionContext createExecutionContext(
            org.neo4j.storageengine.api.StorageEngine storageEngine,
            org.neo4j.io.pagecache.context.CursorContext context,
            org.neo4j.kernel.impl.api.OverridableSecurityContext securityContext,
            org.neo4j.kernel.impl.api.parallel.ExecutionContextCursorTracer cursorTracer,
            org.neo4j.io.pagecache.context.CursorContext parentContext,
            org.neo4j.internal.kernel.api.TokenRead tokenRead,
            org.neo4j.internal.kernel.api.IndexMonitor monitor,
            org.neo4j.memory.MemoryTracker memoryTracker,
            org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler authorizationHandler,
            org.neo4j.storageengine.api.StorageReader storageReader,
            org.neo4j.internal.schema.SchemaState schemaState,
            org.neo4j.kernel.impl.api.index.IndexingService indexingService,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore indexStatistics,
            org.neo4j.collection.Dependencies dependencies,
            org.neo4j.kernel.impl.locking.LockManager.Client lockClient,
            org.neo4j.lock.LockTracer lockTracer,
            org.neo4j.values.ElementIdMapper elementIdMapper,
            org.neo4j.kernel.api.KernelTransaction parent,
            java.util.function.Supplier<org.neo4j.kernel.impl.api.ClockContext> clock,
            java.util.List<java.lang.AutoCloseable> otherResources,
            org.neo4j.kernel.api.procedure.ProcedureView procedures,
            boolean multiVersioned,
            org.neo4j.logging.LogProvider logProvider,
            org.neo4j.configuration.Config config) {
        long sequence = parent.getTransactionSequenceNumber();
        var lease = securityContext.originalSecurityContext() instanceof LeasedSecurityContext leasedContext
                ? leasedContext.lease()
                : null;
        // Upstream token reads otherwise check only the pooled parent, unlike data/schema workers.
        var guardedTokens = new org.neo4j.kernel.impl.newapi.KernelTokenRead.ForThreadExecutionContextScope(
                storageReader, workerTokenHolders, securityContext, () -> {
                    assertWorkerActive(cursorTracer);
                    if (parent.getTransactionSequenceNumber() != sequence)
                        throw new IllegalStateException("Worker belongs to a retired transaction");
                    if (lease != null) lease.assertValid();
                    parent.assertOpen();
                });
        return new org.neo4j.kernel.impl.api.parallel.ThreadExecutionContext(
                storageEngine,
                context,
                securityContext,
                cursorTracer,
                parentContext,
                guardedTokens,
                monitor,
                memoryTracker,
                authorizationHandler,
                storageReader,
                schemaState,
                indexingService,
                indexStatistics,
                dependencies,
                lockClient,
                lockTracer,
                elementIdMapper,
                parent,
                workerKernelVersion,
                clock,
                otherResources,
                procedures,
                multiVersioned,
                logProvider,
                this,
                config) {
            private final java.util.concurrent.atomic.AtomicBoolean completionStarted =
                    new java.util.concurrent.atomic.AtomicBoolean();

            @Override
            public void complete() {
                if (!completionStarted.compareAndSet(false, true)) return;
                try {
                    super.complete();
                } finally {
                    // Even failed resource cleanup retires this worker's security scope.
                    cursorTracer.complete();
                }
            }

            @Override
            public void performCheckBeforeOperation() {
                assertWorkerActive(cursorTracer);
                super.performCheckBeforeOperation();
            }

            @Override
            public boolean isTransactionOpen() {
                return !cursorTracer.isCompleted() && super.isTransactionOpen();
            }
        };
    }

    private static void assertWorkerActive(org.neo4j.kernel.impl.api.parallel.ExecutionContextCursorTracer tracer) {
        if (tracer.isCompleted()) throw new IllegalStateException("Worker execution scope has completed");
    }

    private static org.neo4j.kernel.api.AssertOpen workerGuard(org.neo4j.kernel.api.AssertOpen original) {
        if (!(original instanceof org.neo4j.kernel.impl.api.parallel.ExecutionContextProcedureKernelTransaction worker))
            return original;
        var tracer = (org.neo4j.kernel.impl.api.parallel.ExecutionContextCursorTracer)
                worker.executionContext().cursorContext().getCursorTracer();
        return () -> {
            assertWorkerActive(tracer);
            original.assertOpen();
        };
    }

    @Override
    public org.neo4j.kernel.impl.newapi.KernelRead createKernelRead(
            org.neo4j.storageengine.api.StorageReader reader,
            org.neo4j.internal.kernel.api.TokenRead tokens,
            org.neo4j.internal.kernel.api.CursorFactory cursors,
            org.neo4j.storageengine.api.cursor.StoreCursors storeCursors,
            org.neo4j.internal.kernel.api.EntityLocks locks,
            org.neo4j.internal.kernel.api.QueryContext query,
            org.neo4j.kernel.api.txstate.TxStateHolder state,
            org.neo4j.internal.kernel.api.SchemaRead schema,
            org.neo4j.kernel.impl.api.index.IndexingService indexing,
            org.neo4j.memory.MemoryTracker memory,
            boolean multiVersioned,
            org.neo4j.kernel.api.AssertOpen assertOpen,
            org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler handler,
            java.util.function.Supplier<SecurityContext> security,
            org.neo4j.kernel.api.AccessModeProvider modes,
            boolean parallel,
            org.neo4j.logging.LogProvider logs) {
        return super.createKernelRead(
                reader,
                tokens,
                cursors,
                storeCursors,
                locks,
                query,
                state,
                schema,
                indexing,
                memory,
                multiVersioned,
                workerGuard(assertOpen),
                handler,
                security,
                modes,
                parallel,
                logs);
    }

    @Override
    public org.neo4j.internal.kernel.api.SchemaRead createSchemaRead(
            org.neo4j.internal.schema.SchemaState schema,
            org.neo4j.kernel.impl.api.index.stats.IndexStatisticsStore statistics,
            org.neo4j.storageengine.api.StorageReader reader,
            org.neo4j.internal.kernel.api.EntityLocks locks,
            org.neo4j.kernel.api.txstate.TxStateHolder state,
            org.neo4j.kernel.impl.api.index.IndexingService indexing,
            org.neo4j.kernel.api.AssertOpen assertOpen,
            org.neo4j.kernel.api.AccessModeProvider modes,
            boolean parallel) {
        return super.createSchemaRead(
                schema, statistics, reader, locks, state, indexing, workerGuard(assertOpen), modes, parallel);
    }

    @Override
    public org.neo4j.kernel.impl.newapi.KernelProcedures.ForThreadExecutionContextScope createProcedures(
            org.neo4j.kernel.api.ExecutionContext worker,
            org.neo4j.common.DependencyResolver dependencies,
            OverridableSecurityContext security,
            org.neo4j.kernel.impl.api.parallel.ExecutionContextProcedureKernelTransaction transaction,
            org.neo4j.internal.kernel.api.security.SecurityAuthorizationHandler handler,
            java.util.function.Supplier<ClockContext> clock,
            org.neo4j.kernel.api.procedure.ProcedureView procedures) {
        var guard = workerGuard(transaction);
        return new org.neo4j.kernel.impl.newapi.KernelProcedures.ForThreadExecutionContextScope(
                worker, dependencies, security, transaction, handler, clock, procedures) {
            @Override
            protected org.neo4j.kernel.impl.newapi.ProcedureCaller getProcedureCaller() {
                guard.assertOpen();
                return super.getProcedureCaller();
            }
        };
    }
}
