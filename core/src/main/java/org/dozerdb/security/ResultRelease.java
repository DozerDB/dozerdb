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

import org.neo4j.gqlstatus.ErrorGqlStatusObject;
import org.neo4j.gqlstatus.ErrorGqlStatusObjectImplementation;
import org.neo4j.gqlstatus.GqlRuntimeException;
import org.neo4j.gqlstatus.GqlStatusInfoCodes;
import org.neo4j.graphdb.QueryStatistics;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.impl.query.QuerySubscriber;
import org.neo4j.values.AnyValue;

/**
 * Result release bound to the originating transaction lease.
 *
 * <p>The release unit is one result record, permitted immediately before its first field reaches the
 * client transport's record handler, and the terminal summary of a result that has fields. The
 * subscriber chain is demand driven, so the check runs inside the client's PULL, after any
 * materialization (ORDER BY, aggregation, buffered operators) and for every batch of a PULL-all.
 */
public final class ResultRelease implements QuerySubscriber {
    private final AuthorizationLease lease;
    private final AuthorizationLifecycle lifecycle;
    private final QuerySubscriber delegate;
    private final Refusal refusal;
    private boolean fields;
    private long released;
    private boolean refused;

    /** Told once that this result's release was refused, and why; it never throws. */
    @FunctionalInterface
    public interface Refusal {
        Refusal NONE = pending -> {};

        /** @param pending whether a policy change that is still committing turned the release away, to be retried */
        void refused(boolean pending);
    }

    private ResultRelease(
            AuthorizationLease lease, AuthorizationLifecycle lifecycle, QuerySubscriber delegate, Refusal refusal) {
        this.lease = lease;
        this.lifecycle = lifecycle;
        this.delegate = delegate;
        this.refusal = refusal;
    }

    public static QuerySubscriber gate(
            AuthorizationLease lease, AuthorizationLifecycle lifecycle, QuerySubscriber delegate) {
        return gate(lease, lifecycle, delegate, Refusal.NONE);
    }

    public static QuerySubscriber gate(
            AuthorizationLease lease, AuthorizationLifecycle lifecycle, QuerySubscriber delegate, Refusal refusal) {
        return lease == null || delegate instanceof ResultRelease
                ? delegate
                : new ResultRelease(lease, lifecycle, delegate, refusal);
    }

    private void permit(String unit) {
        lifecycle.beforeOutputPermission(lease);
        try {
            lease.acquireOutputPermit();
        } catch (RuntimeException ended) {
            refused = true;
            // A policy change that is still committing turns the release away, to be retried; any other end is final.
            refusal.refused(ended instanceof org.neo4j.graphdb.TransientFailureException);
            throw new Refused(ended, unit, released);
        }
        lifecycle.outputPermitted(lease);
    }

    private void assertNotRefused() {
        if (refused) throw new IllegalStateException("Result release was refused");
    }

    @Override
    public void onResult(int numberOfFields) throws Exception {
        fields = numberOfFields > 0;
        delegate.onResult(numberOfFields);
    }

    @Override
    public void onRecord() throws Exception {
        assertNotRefused();
        permit("result record " + (released + 1));
        released++;
        delegate.onRecord();
    }

    @Override
    public void onField(int offset, AnyValue value) throws Exception {
        assertNotRefused();
        delegate.onField(offset, value);
    }

    @Override
    public void onRecordCompleted() throws Exception {
        assertNotRefused();
        delegate.onRecordCompleted();
    }

    @Override
    public void onError(Throwable throwable) throws Exception {
        delegate.onError(throwable);
    }

    @Override
    public void onResultCompleted(QueryStatistics statistics) {
        if (fields && !refused) {
            try {
                permit("the result summary");
            } catch (Refused summary) {
                // Counters, notifications and plans follow this call; report the refusal instead.
                QuerySubscriber.safelyOnError(delegate, summary);
                return;
            }
        }
        if (!refused) delegate.onResultCompleted(statistics);
    }

    @Override
    public void onValueMapperCreated(org.neo4j.values.ValueMapper<Object> valueMapper) {
        delegate.onValueMapperCreated(valueMapper);
    }

    /** Fixed text and the ended authority's fixed status; no cause or arbitrary message is retained. */
    static final class Refused extends GqlRuntimeException implements Status.HasStatus {
        private final Status status;

        Refused(RuntimeException ended, String unit, long released) {
            super(
                    gql(ended),
                    "OUTPUT_RELEASE_REFUSED: authorization ended before " + unit
                            + " of this statement was released; earlier records released: " + released
                            + ". Those records were released under prior authorization and are not retracted.");
            this.status = ended instanceof Status.HasStatus known ? known.status() : Status.Security.Unauthorized;
        }

        private static ErrorGqlStatusObject gql(RuntimeException ended) {
            return ended instanceof GqlRuntimeException known && known.gqlStatusObject() != null
                    ? known.gqlStatusObject()
                    : ErrorGqlStatusObjectImplementation.from(GqlStatusInfoCodes.STATUS_42NFF)
                            .build();
        }

        @Override
        public Status status() {
            return status;
        }
    }
}
