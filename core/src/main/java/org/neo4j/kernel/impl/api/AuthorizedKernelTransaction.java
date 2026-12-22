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

    AuthorizedKernelTransaction(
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
                multiVersioned,
                mode);
        this.workerTokenHolders = tokenHolders;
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
            org.neo4j.kernel.api.procedure.ProcedureView procedures) {
        if (context instanceof LeasedSecurityContext leasedContext) {
            // At this pin initialization takes no start time: the bound runs from this admission.
            long duration = timeout.timeoutNanos();
            long now = authorizationClock.nanos();
            long deadline = Long.MAX_VALUE;
            if (duration > 0 && duration < Long.MAX_VALUE)
                deadline = now > Long.MAX_VALUE - duration ? Long.MAX_VALUE : now + duration;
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
        super.initialize(lastCommitted, type, context, timeout, sequence, connection, procedures);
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
    public long commit(org.neo4j.kernel.api.KernelTransaction.KernelTransactionMonitor monitor)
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
        public org.neo4j.kernel.impl.transaction.log.LogAppendEvent beginLogAppend() {
            // First: whatever fails from here on, the log may hold the transaction.
            permit.storageStarted();
            return event.beginLogAppend();
        }

        @Override
        public org.neo4j.kernel.impl.transaction.tracing.StoreApplyEvent beginStoreApply() {
            return event.beginStoreApply();
        }

        @Override
        public void chunkAppended(int chunkNumber, long transactionSequenceNumber, long transactionId) {
            event.chunkAppended(chunkNumber, transactionSequenceNumber, transactionId);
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

    /** One worker's security scope: the admitted lease, the parent's sequence and the worker's own completion. */
    private static final class WorkerScope {
        final AuthorizationLease lease;
        final long sequence;
        volatile org.neo4j.kernel.impl.api.parallel.ExecutionContextCursorTracer tracer;

        WorkerScope(AuthorizationLease lease, long sequence) {
            this.lease = lease;
            this.sequence = sequence;
        }

        boolean completed() {
            var worker = tracer;
            return worker != null && worker.isCompleted();
        }
    }

    private final ThreadLocal<WorkerScope> workerScope = new ThreadLocal<>();

    private static final String ASSERT_OPEN = "assertOpen";
    private static final String IS_OPEN = "isOpen";

    /** The parent's zero-argument open checks that the worker's view answers itself; a test pins them. */
    static final java.util.Set<String> WORKER_OPEN_CHECKS = java.util.Set.of(ASSERT_OPEN, IS_OPEN);

    @Override
    public org.neo4j.kernel.api.ExecutionContext createExecutionContext(
            org.neo4j.memory.HeapEstimatorCacheConfig cache) {
        assertOpen();
        var scope = new WorkerScope(authorizationLease, getTransactionSequenceNumber());
        workerScope.set(scope);
        try {
            var worker = super.createExecutionContext(cache);
            scope.tracer = (org.neo4j.kernel.impl.api.parallel.ExecutionContextCursorTracer)
                    worker.cursorContext().getCursorTracer();
            return worker;
        } finally {
            workerScope.remove();
        }
    }

    /**
     * At this pin every check a worker makes (data, schema and token reads, procedures, locks) goes through the
     * parent transaction it was handed, and upstream hands it the pooled transaction. The worker receives this
     * view instead: it refuses once the worker has completed, once the pooled parent serves another transaction,
     * and once the admitted lease has ended; everything else is the parent's own behaviour.
     */
    @Override
    protected org.neo4j.kernel.api.KernelTransaction workerParent() {
        var scope = workerScope.get();
        if (scope == null) return this;
        return (org.neo4j.kernel.api.KernelTransaction) java.lang.reflect.Proxy.newProxyInstance(
                org.neo4j.kernel.api.KernelTransaction.class.getClassLoader(),
                new Class<?>[] {org.neo4j.kernel.api.KernelTransaction.class},
                (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "toString" -> "Worker view of " + AuthorizedKernelTransaction.this;
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == arguments[0];
                            default -> throw new IllegalStateException("Unexpected worker view object method");
                        };
                    }
                    if (method.getName().equals(ASSERT_OPEN) && method.getParameterCount() == 0) {
                        if (scope.completed()) throw new IllegalStateException("Worker execution scope has completed");
                        if (getTransactionSequenceNumber() != scope.sequence)
                            throw new IllegalStateException("Worker belongs to a retired transaction");
                        if (scope.lease != null) scope.lease.assertValid();
                        assertOpen();
                        return null;
                    }
                    if (method.getName().equals(IS_OPEN) && method.getParameterCount() == 0)
                        return !scope.completed() && getTransactionSequenceNumber() == scope.sequence && isOpen();
                    try {
                        return method.invoke(AuthorizedKernelTransaction.this, arguments);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }
}
