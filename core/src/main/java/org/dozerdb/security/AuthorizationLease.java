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

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.neo4j.graphdb.security.AuthTokenExpiredException;
import org.neo4j.graphdb.security.AuthorizationViolationException;

/** Security validity is separate from the immutable operation mode and the kernel's cluster lease. */
public final class AuthorizationLease {
    /**
     * What an admission fixed for its lease and every lease derived from it.
     *
     * @param dependencies what the admitted authority was read from, as its policy snapshot states
     */
    public record Origin(
            UUID id,
            String principalId,
            String authenticatingUser,
            String executingUser,
            String credentialId,
            long policyRevision,
            java.util.Set<String> dependencies,
            UUID databaseId,
            long deadlineNanos,
            IndependentEffects independentEffects) {
        public Origin(
                UUID id,
                String principalId,
                String authenticatingUser,
                String executingUser,
                String credentialId,
                long policyRevision,
                java.util.Set<String> dependencies,
                UUID databaseId,
                long deadlineNanos) {
            this(
                    id,
                    principalId,
                    authenticatingUser,
                    executingUser,
                    credentialId,
                    policyRevision,
                    dependencies,
                    databaseId,
                    deadlineNanos,
                    new IndependentEffects());
        }

        public Origin {
            Objects.requireNonNull(independentEffects);
            dependencies = java.util.Set.copyOf(dependencies);
        }
    }

    /**
     * The external credential a lease was admitted with: its own deadline in the lease clock's domain, and
     * whether the key that signed it is still trusted. Native leases have none.
     */
    public record Credential(long deadlineNanos, BooleanSupplier trusted) {
        public Credential {
            Objects.requireNonNull(trusted);
        }
    }

    /** Bounded evidence shared by the origin; no authorization decision reads this state. */
    public static final class IndependentEffects {
        private final AtomicBoolean entered = new AtomicBoolean();
        private final AtomicBoolean completed = new AtomicBoolean();
        /** One of the effects is a protected action, not only a new name or another transaction of the admission. */
        private final AtomicBoolean protectedAction = new AtomicBoolean();

        private final java.util.concurrent.atomic.AtomicInteger pendingCommits =
                new java.util.concurrent.atomic.AtomicInteger();

        private IndependentEffects() {}
    }

    private final NativePolicy policy;
    private final Origin origin;
    private final UUID databaseId;
    private final long transactionSequence;
    private final Runnable cancellation;
    private final long deadlineNanos;
    private final LongSupplier clock;
    private final Credential credential;
    private final AtomicBoolean credentialExpired = new AtomicBoolean();

    /** What ended a lease, other than its credential's expiry, which has its own status. */
    private enum End {
        /** A published policy change reached the admitted authority. */
        POLICY_CHANGE,
        /** A withdrawn signing key, the admitted time, or a host signal that no published change accounts for. */
        OTHER
    }

    /**
     * Why this lease ended, {@code null} while it has not: what the first check or change to end it found. It is
     * written once and never replaced, so a later publication, signal or check leaves the first cause standing.
     * Every permission decision reads only whether it is set.
     */
    private final AtomicReference<End> end = new AtomicReference<>();

    private final AtomicBoolean retired = new AtomicBoolean();
    /**
     * A check found the admitted time over and had found no other end. A policy change published between that check
     * and this note is not excluded: the check takes no ordering lock. Read by no decision.
     */
    private volatile boolean admittedTimeOver;

    private final AtomicBoolean endedLineWritten = new AtomicBoolean();
    private final AtomicBoolean timeOverLineWritten = new AtomicBoolean();
    private final AtomicBoolean pendingLineWritten = new AtomicBoolean();
    /**
     * The published revision up to which no policy change reached this lease's authority. It only moves forward:
     * every writer advances it to a revision it verified, never back.
     */
    private final AtomicLong clearedThroughRevision;

    private CommitPermit commitPermit;
    private volatile CommitPermit lastCommitPermit;
    private boolean readOnlyAcknowledgment;
    private int activeEffects;

    /** One protected operation, granted before entry without holding the coordinator through its I/O. */
    public final class EffectPermit implements AutoCloseable {
        private boolean closed;

        private EffectPermit() {}

        @Override
        public void close() {
            Runnable signal = null;
            synchronized (policy.ordering()) {
                if (closed) return;
                closed = true;
                activeEffects--;
                if (activeEffects == 0 && commitPermit == null && ended() && !retired.get()) signal = cancellation;
            }
            if (signal != null) signal.run();
        }
    }

    /** The permission of a protected action. */
    public EffectPermit acquireEffectPermit() {
        var permit = acquireNamePermit();
        origin.independentEffects().protectedAction.set(true);
        return permit;
    }

    /** The permission to create a label, a relationship type or a property key, which commits on its own. */
    public EffectPermit acquireNamePermit() {
        synchronized (policy.ordering()) {
            policy.assertAvailable(this);
            assertValid();
            origin.independentEffects().entered.set(true);
            activeEffects++;
            return new EffectPermit();
        }
    }

    /** A trusted protected action/child commit returned; this records evidence, never permission. */
    public void independentEffectCompleted() {
        origin.independentEffects().completed.set(true);
    }

    private enum Receipt {
        NONE,
        READ_ONLY,
        CHANGED
    }

    /** One already-authorized commit; issuance, rather than I/O completion, is ordered. */
    public final class CommitPermit implements AutoCloseable {
        private boolean closed;
        private volatile boolean entered;
        private volatile boolean storageStarted;
        private volatile Receipt receipt = Receipt.NONE;
        private final AtomicBoolean pendingReceipt = new AtomicBoolean();

        private CommitPermit() {}

        private void enter() {
            origin.independentEffects().pendingCommits.incrementAndGet();
            pendingReceipt.set(true);
            entered = true;
        }

        /** The commit process is entered: the final permission must be live. Nothing is recorded. */
        public void assertEntered() {
            synchronized (policy.ordering()) {
                if (closed || !entered) throw new IllegalStateException("Storage commit has no live final permission");
            }
        }

        /**
         * The append to the transaction log begins. Until here a failure of the commit shows that nothing was
         * stored; from here on it does not, and a policy change this commit makes can no longer be given up.
         */
        public void storageStarted() {
            synchronized (policy.ordering()) {
                if (closed || !entered) throw new IllegalStateException("Storage commit has no live final permission");
                storageStarted = true;
                policy.storageCommitStarted(AuthorizationLease.this);
            }
        }

        /** No allocation, store access or callbacks: preserve the actual commit return before reset. */
        public void committed(boolean readOnly) {
            receipt = readOnly ? Receipt.READ_ONLY : Receipt.CHANGED;
            if (!readOnly) independentEffectCompleted();
            if (pendingReceipt.compareAndSet(true, false))
                origin.independentEffects().pendingCommits.decrementAndGet();
        }

        @Override
        public void close() {
            synchronized (policy.ordering()) {
                if (closed) return;
                closed = true;
                if (pendingReceipt.compareAndSet(true, false)) {
                    if (storageStarted) origin.independentEffects().entered.set(true);
                    origin.independentEffects().pendingCommits.decrementAndGet();
                }
                if (commitPermit == this) commitPermit = null;
            }
        }
    }

    AuthorizationLease(
            NativePolicy policy,
            Origin origin,
            UUID databaseId,
            long transactionSequence,
            Runnable cancellation,
            long deadlineNanos,
            LongSupplier clock) {
        this(policy, origin, databaseId, transactionSequence, cancellation, deadlineNanos, clock, null);
    }

    /** @param credential the external credential this lease cannot outlive, or {@code null} */
    AuthorizationLease(
            NativePolicy policy,
            Origin origin,
            UUID databaseId,
            long transactionSequence,
            Runnable cancellation,
            long deadlineNanos,
            LongSupplier clock,
            Credential credential) {
        this.policy = policy;
        this.origin = origin;
        this.databaseId = databaseId;
        this.transactionSequence = transactionSequence;
        this.cancellation = cancellation;
        this.clearedThroughRevision = new AtomicLong(origin.policyRevision());
        this.credential = credential;
        this.deadlineNanos = credential == null ? deadlineNanos : Math.min(deadlineNanos, credential.deadlineNanos());
        this.clock = clock;
    }

    /**
     * Nanoseconds of the lease clock left before the admitting credential expires, or {@link Long#MAX_VALUE} for
     * a lease without an external credential.
     */
    public long credentialRemainingNanos() {
        return credential == null ? Long.MAX_VALUE : credential.deadlineNanos() - clock.getAsLong();
    }

    public Origin origin() {
        return origin;
    }

    public UUID databaseId() {
        return databaseId;
    }

    public long transactionSequence() {
        return transactionSequence;
    }

    public void register() {
        policy.register(this);
    }

    /** The password command commits an inner mutation, then closes its read-only outer envelope. */
    public void preauthorizeReadOnlyAcknowledgment() {
        synchronized (policy.ordering()) {
            policy.assertAvailable(this);
            assertValid();
            if (commitPermit != null) throw new IllegalStateException("Commit permission already issued");
            commitPermit = new CommitPermit();
            lastCommitPermit = commitPermit;
            readOnlyAcknowledgment = true;
        }
    }

    public CommitPermit acquireCommitPermit(boolean hasChanges) {
        synchronized (policy.ordering()) {
            if (!retired.get() && readOnlyAcknowledgment && !hasChanges && commitPermit != null) {
                readOnlyAcknowledgment = false;
                commitPermit.enter();
                return commitPermit;
            }
            assertValid();
            if (commitPermit != null) throw new IllegalStateException("Commit permission already issued");
            policy.commitPermitted(this);
            commitPermit = new CommitPermit();
            commitPermit.enter();
            lastCommitPermit = commitPermit;
            return commitPermit;
        }
    }

    /**
     * One result release unit: a fresh ordered check, made immediately before a record or a result's
     * terminal summary is handed to the client transport. Nothing is held afterwards: publication never
     * waits for released output, and a unit permitted earlier is not retracted.
     */
    public void acquireOutputPermit() {
        synchronized (policy.ordering()) {
            // Same order as final commit permission: an ended lease reports its own status first.
            assertValid();
            policy.outputPermitted(this);
        }
    }

    /**
     * Whether the last commit this lease permitted began its append to the transaction log or returned. Such a commit was not
     * refused, whatever failed afterwards: the security log does not call it so. Read by no decision.
     */
    public boolean commitReachedStorage() {
        var permit = lastCommitPermit;
        return permit != null && (permit.storageStarted || permit.receipt != Receipt.NONE);
    }

    /**
     * What a failed commit is reported as. One that a constraint of the database refused before anything was stored is
     * thrown as Neo4j's own refusal. Neither the names the transaction created nor the other transactions of its
     * admission (the batches of {@code CALL ... IN TRANSACTIONS}) change that answer: clients match on it, and
     * Cypher's {@code ON ERROR} goes on to the next batch only after a client or transient error. After a protected
     * action the same status comes in another type, because {@code ON ERROR RETRY} repeats Neo4j's, and the text says
     * first what is known of the action.
     */
    public RuntimeException commitFailure(Throwable original, org.neo4j.common.TokenNameLookup names)
            throws org.neo4j.internal.kernel.api.exceptions.ConstraintViolationTransactionFailureException {
        NativeConstraintDiagnostic diagnostic = null;
        if (!commitReachedStorage()) {
            try {
                diagnostic = NativeConstraintDiagnostic.capture(original, names);
            } catch (RuntimeException unavailable) {
                // Unknown host shapes or unavailable tokens retain the fixed, redacted outcome.
            }
        }
        if (diagnostic == null) return commitFailure(original);
        if (origin.independentEffects().protectedAction.get())
            return diagnostic.afterProtectedAction(independentOutcome());
        throw diagnostic.refusal();
    }

    /** What the other effects of this admission are, or {@code null} when it has none. */
    private String independentOutcome() {
        var effects = origin.independentEffects();
        boolean action = effects.protectedAction.get();
        if (effects.completed.get())
            return "COMMITTED_BUT_UNACKNOWLEDGED: "
                    + (action
                            ? "an independent protected action completed"
                            : "an independent commit (a new name or another transaction of the same request) completed")
                    + "; this enclosing commit did not complete. Other entered effects may be uncertain.";
        if (effects.entered.get() || effects.pendingCommits.get() != 0)
            return "UNCERTAIN: "
                    + (action
                            ? "an independent protected action entered"
                            : "an independent commit (a new name or another transaction of the same request) entered")
                    + "; effects may have occurred although this enclosing commit did not complete.";
        return null;
    }

    /** This captured lease survives reset; never inspect the current borrower of a pooled KTI. */
    public RuntimeException commitFailure(Throwable original) {
        var permit = lastCommitPermit;
        boolean beforeEffect = false;
        var status = original instanceof org.neo4j.kernel.api.exceptions.Status.HasStatus known
                ? known.status()
                : org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionCommitFailed;
        String message;
        if (permit != null && permit.receipt != Receipt.NONE) {
            message = "COMMITTED_BUT_UNACKNOWLEDGED: transaction commit completed; acknowledgment failed ("
                    + permit.receipt + ").";
            status = org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionCommitFailed;
        } else if (permit != null && permit.entered && permit.storageStarted) {
            message = "UNCERTAIN: commit entered without a completion receipt; effects may have occurred.";
            status = org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionCommitFailed;
        } else if ((message = independentOutcome()) != null) {
            // Drivers repeat a transaction by themselves after a transient error or an ended authorization. They must
            // not repeat a protected action, nor work whose authorization ended while a part of it was committed.
            // Otherwise the status stays Neo4j's: a new name or another batch is no reason to report a deadlock as a
            // failure of the database, which would also end CALL ... IN TRANSACTIONS ... ON ERROR.
            if (origin.independentEffects().protectedAction.get()
                    || status instanceof org.neo4j.kernel.api.exceptions.Status.Security
                    || refusedForPolicyChange(original))
                status = org.neo4j.kernel.api.exceptions.Status.Transaction.TransactionCommitFailed;
            else beforeEffect = true;
        } else {
            beforeEffect = true;
            message = "CANCELLED_BEFORE_EFFECT: this transaction did not enter storage commit.";
            // A commit reads the host's termination mark once, when it starts. One that a policy change ended after
            // that reading is refused by a lease as unauthorized; its client is answered as the termination
            // answers every other one. The refusal itself says what it was for: no state of this lease is read,
            // which a later publication or signal could have changed since. An expired credential and every other
            // refusal keep their own status.
            if (status == org.neo4j.kernel.api.exceptions.Status.Security.Unauthorized
                    && refusedForPolicyChange(original))
                status = org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired;
        }
        // Only owned typed reasons can contribute diagnostics; arbitrary callback text/causes stay excluded.
        Throwable reason = original;
        for (int depth = 0; reason != null && depth < 16; depth++, reason = reason.getCause()) {
            if (reason instanceof NativePolicy.LastAdministratorRefused) {
                // The administrator's own request is refused, not failed: a client error that says why.
                message += " " + NativePolicy.LAST_ADMINISTRATOR_MESSAGE;
                if (beforeEffect) status = org.neo4j.kernel.api.exceptions.Status.Statement.ArgumentError;
                break;
            }
        }
        // A fixed outcome response must not retain arbitrary callback messages or credentials in causes.
        var gql = org.neo4j.gqlstatus.ErrorGqlStatusObjectImplementation.from(
                        org.neo4j.gqlstatus.GqlStatusInfoCodes.STATUS_50N00)
                .withParam(org.neo4j.gqlstatus.GqlParams.StringParam.msgTitle, "AuthorizationCommit")
                .withParam(org.neo4j.gqlstatus.GqlParams.StringParam.msg, message);
        return new org.neo4j.graphdb.TransactionFailureException(gql.build(), message, status);
    }

    /**
     * Travels with a refusal that a lease issued because a published policy change had ended it. The refusal
     * stays exactly what the host's factory builds, and a commit's failure reaches {@link #commitFailure}
     * wrapped by the host, after rollback and reset: the note stays attached to the refusal on that way. It names
     * the admission, so that only a refusal of this transaction's own authority is read as its end.
     */
    private static final class PolicyChangeEnded extends RuntimeException {
        private final transient UUID originId;

        PolicyChangeEnded(UUID originId) {
            super("A policy change ended the authorization of this transaction.", null, false, false);
            this.originId = originId;
        }
    }

    /** The refusal of a check that found this lease ended by {@code cause}, now or earlier. */
    private AuthorizationViolationException refusal(End cause) {
        var refusal = AuthorizationViolationException.permissionDeniedUnauthorized();
        if (cause == End.POLICY_CHANGE) refusal.addSuppressed(new PolicyChangeEnded(origin.id()));
        return refusal;
    }

    /**
     * Whether {@code failure} is, or was caused by, a refusal that a lease of this admission issued because a
     * policy change had ended it.
     */
    private boolean refusedForPolicyChange(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (!(failure instanceof AuthorizationViolationException)) continue;
            // The host may add its own suppressed failures, of rollback or cleanup, in any position.
            for (var note : failure.getSuppressed())
                if (note instanceof PolicyChangeEnded issued && origin.id().equals(issued.originId)) return true;
        }
        return false;
    }

    /**
     * The answer to a statement that did not start because {@code refused} met it. A statement that a lease of
     * this admission refused because a policy change had ended it is answered as the host answers every statement
     * of the transaction once its termination has arrived: the client is told the same before and after that
     * signal. The refusal itself says what it was for, as for {@link #commitFailure}: only the immutable identity
     * of this lease's admission is read, no mutable state of the lease. It applies to every statement acquisition,
     * a client's and a server-side caller's alike (a procedure using the Java API, the policy audit event's
     * completion). Every other refusal, an expired credential and whatever else stopped the statement are
     * returned as they are.
     *
     * <p>The answer is built as the host's {@code assertOpen} builds it at the 5.26 pin, with the constructor it
     * calls there.
     */
    public RuntimeException statementFailure(RuntimeException refused) {
        return refusedForPolicyChange(refused)
                ? new org.neo4j.graphdb.TransactionTerminatedException(
                        org.neo4j.kernel.api.exceptions.Status.Security.AuthorizationExpired)
                : refused;
    }

    public void assertValid() {
        if (retired.get()) throw AuthorizationViolationException.permissionDeniedUnauthorized();
        assertDerivationAllowed();
    }

    /**
     * Handing out the admitted mode. Some kernel reads make no check of their own before they answer (at the 5.26
     * pin: the count-store reads and the seeks of the locking unique lookups) but all ask for the mode each
     * time, so an ended lease refuses there. Work that was permitted before the end, a commit holding its final
     * permission or a protected effect in progress, may still finish.
     */
    public void assertModeAvailable() {
        try {
            assertValid();
        } catch (RuntimeException ended) {
            // Only an ended lease takes the coordinator; a live one stays lock-free on this hot path.
            synchronized (policy.ordering()) {
                if (!retired.get() && (commitPermit != null || activeEffects != 0)) return;
            }
            throw ended;
        }
    }

    public long deadlineNanos() {
        return deadlineNanos;
    }

    /** The security log's reason for a transaction whose authorization ended, however that is noticed. */
    public static final String AUTHORIZATION_ENDED = "AUTHORIZATION_ENDED";

    /**
     * For a request after the admitted time of a transaction, when a check found that time over before it found
     * another end. A policy change or a withdrawn key may have followed.
     */
    public static final String ADMITTED_TIME_OVER = "ADMITTED_TIME_OVER";

    /** For a request turned away while a policy change that concerns the user is committing. */
    public static final String POLICY_CHANGE_PENDING = "POLICY_CHANGE_PENDING";

    /**
     * Whether a security log line with {@code reason} is the first for this lease's transaction. A transaction has
     * one line for each reason: its termination and every request refused because the authorization ended share
     * one, and a line with another reason does not use that one up. No authorization decision reads this state.
     */
    public boolean firstLine(String reason) {
        var written =
                switch (reason) {
                    case ADMITTED_TIME_OVER -> timeOverLineWritten;
                    case POLICY_CHANGE_PENDING -> pendingLineWritten;
                    default -> endedLineWritten;
                };
        return written.compareAndSet(false, true);
    }

    /**
     * How the security log names the end of this lease: {@link #ADMITTED_TIME_OVER} when a check found the
     * admitted time over before it found another end, also if a policy change or a withdrawn key followed;
     * {@link #AUTHORIZATION_ENDED} for a credential or policy cause; {@code null} while no check or change has
     * ended it. It reads what earlier checks recorded and records nothing itself; a retired lease that nothing
     * else ended has no reason.
     */
    public String endReason() {
        if (credentialExpired.get()) return AUTHORIZATION_ENDED;
        if (!ended()) return null;
        return admittedTimeOver ? ADMITTED_TIME_OVER : AUTHORIZATION_ENDED;
    }

    /**
     * A captured procedure service may outlive a transaction, but never its security bound. An expired admitting
     * credential is reported as such, so that clients renew it; every other end is unauthorized.
     *
     * <p>A refusal states what its own check found: the cause recorded when the lease had ended before, otherwise
     * what this check met first, also when another cause is recorded at the same moment and stands as the
     * lease's.
     */
    public void assertDerivationAllowed() {
        if (credentialExpired.get()) throw new AuthTokenExpiredException("Authentication info expired.");
        var earlier = end.get();
        if (earlier != null) throw refusal(earlier);
        if (reachedByPolicyChange()) throw refusal(End.POLICY_CHANGE);
        if (credential != null && !credential.trusted().getAsBoolean()) {
            end.compareAndSet(null, End.OTHER);
            throw refusal(End.OTHER);
        }
        if (deadlineNanos != Long.MAX_VALUE) {
            long now = clock.getAsLong();
            if (now - deadlineNanos >= 0) {
                if (credential != null && now - credential.deadlineNanos() >= 0) {
                    end.compareAndSet(null, End.OTHER);
                    credentialExpired.set(true);
                    throw new AuthTokenExpiredException("Authentication info expired.");
                }
                // Reached only while nothing else has ended the lease; stated before the end itself is.
                admittedTimeOver = true;
                end.compareAndSet(null, End.OTHER);
                throw refusal(End.OTHER);
            }
        }
    }

    /**
     * Whether a policy change published since admission reached this authority, which ends the lease for that
     * cause unless it had ended before. Publication ends a registered lease itself, but shows its revision before
     * it visits the leases: this check serves a lease that publication has not visited yet, and one that is not
     * registered yet or any more. It needs no visit to know the cause, and costs one comparison while nothing was
     * published.
     */
    private boolean reachedByPolicyChange() {
        long published = policy.publishedRevision();
        long cleared = clearedThroughRevision.get();
        if (published == cleared) return false;
        // The check covers every revision up to the one it reads itself, which is at least the one read above.
        if (policy.changedSince(cleared, origin.dependencies())) {
            end.compareAndSet(null, End.POLICY_CHANGE);
            return true;
        }
        clearedThroughRevision.accumulateAndGet(published, Math::max);
        return false;
    }

    /**
     * A lease derived from {@code parent} shares its origin, so what no change reached for the parent no change
     * reached for this lease either: a long-lived parent's child does not start from the admission revision.
     */
    AuthorizationLease continuingFrom(AuthorizationLease parent) {
        if (parent != null && parent.origin == origin)
            clearedThroughRevision.accumulateAndGet(parent.clearedThroughRevision.get(), Math::max);
        return this;
    }

    /**
     * A publication that did not reach this registered lease moved the policy from {@code previous} to
     * {@code current}. Only a lease cleared through {@code previous} is thereby cleared through {@code current}.
     */
    void advanceCleared(long previous, long current) {
        clearedThroughRevision.compareAndSet(previous, current);
    }

    /** Whether a policy change or a failed check already ended this lease. */
    boolean ended() {
        return end.get() != null;
    }

    /**
     * A publication that reached this registered lease's authority ends it, unless it had ended before. Called
     * under the coordinator.
     */
    void endByPolicyChange() {
        end.compareAndSet(null, End.POLICY_CHANGE);
    }

    /**
     * The signal a publication owes this ended lease, or {@code null} if it owes none. Called under the
     * coordinator.
     */
    Runnable cancellationAfterEnd() {
        // Ending and signalling are independent: a synchronous guard may already have observed this revision, an
        // earlier own-lineage publication skipped signalling, or a check ended the lease for another cause.
        // Publication does not retract an already granted final commit permission.
        // All fresh operation, derivation and permission checks still see the end.
        return retired.get() || commitPermit != null || activeEffects != 0 ? null : cancellation;
    }

    /** Recheck a sequence-bound publication signal, including a parent's registered-child cascade. */
    public boolean cancelForPolicyPublication(long expectedSequence, BooleanSupplier signal) {
        return cancel(expectedSequence, signal, false);
    }

    /**
     * The admitting credential's deadline has passed while the transaction was open or running. As for a
     * publication, a transaction that already holds final commit permission or runs a protected effect is not
     * cancelled; every later check reports the credential as expired.
     */
    public boolean cancelForCredentialExpiry(long expectedSequence, BooleanSupplier signal) {
        if (credential == null) return false;
        return cancel(expectedSequence, signal, true);
    }

    private boolean cancel(long expectedSequence, BooleanSupplier signal, boolean credentialExpiry) {
        synchronized (policy.ordering()) {
            if (retired.get() || transactionSequence != expectedSequence || commitPermit != null || activeEffects != 0)
                return false;
            // Close admission before releasing the coordinator; never hold it across kernel cancellation.
            if (credentialExpiry) credentialExpired.set(true);
            // The signal ends a lease that nothing ended yet, as a parent's does to a child that publication did
            // not visit. It is no evidence of its own cause: a publication also signals a lease that a withdrawn
            // key or the admitted time ended earlier. The cause is a policy change only if a published one reached
            // this authority.
            else if (!ended() && !reachedByPolicyChange()) end.compareAndSet(null, End.OTHER);
        }
        return signal.getAsBoolean();
    }

    /** Capture while ownership is known; the callback itself atomically checks the original sequence. */
    public Runnable cancellation() {
        return cancellation;
    }

    public void retire() {
        if (retired.compareAndSet(false, true)) {
            synchronized (policy.ordering()) {
                if (commitPermit != null) commitPermit.close();
                readOnlyAcknowledgment = false;
                policy.retire(this);
            }
        }
    }
}
