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

import org.neo4j.common.TokenNameLookup;
import org.neo4j.internal.kernel.api.exceptions.ConstraintViolationTransactionFailureException;
import org.neo4j.internal.kernel.api.exceptions.DeletedNodeStillHasRelationshipsException;
import org.neo4j.internal.kernel.api.exceptions.schema.ConstraintValidationException;
import org.neo4j.kernel.api.exceptions.index.IndexEntryConflictException;
import org.neo4j.kernel.api.exceptions.schema.NodePropertyExistenceException;
import org.neo4j.kernel.api.exceptions.schema.PropertyTypeException;
import org.neo4j.kernel.api.exceptions.schema.RelationshipPropertyExistenceException;
import org.neo4j.kernel.api.exceptions.schema.UniquePropertyValueValidationException;

/**
 * Recreates pinned native constraint explanations, never callback exception trees. At this pin the kernel
 * reports a constraint refusal at commit with its user message and no GQL status object of its own, so the
 * diagnostic carries the regenerated message only and the client sees what it saw before.
 */
record NativeConstraintDiagnostic(String message) {
    /**
     * Neo4j's own type with the regenerated text. The kernel's exception mapping, Cypher's batches and Bolt tell a
     * constraint refusal by it.
     */
    ConstraintViolationTransactionFailureException refusal() {
        return new ConstraintViolationTransactionFailureException(message);
    }

    /** The same status in a type that Cypher does not repeat, for a transaction whose protected action already ran. */
    org.neo4j.graphdb.TransactionFailureException afterProtectedAction(String outcome) {
        return new org.neo4j.graphdb.TransactionFailureException(
                outcome + " " + message, org.neo4j.kernel.api.exceptions.Status.Schema.ConstraintValidationFailed);
    }

    static NativeConstraintDiagnostic capture(Throwable failure, TokenNameLookup names) {
        // The kernel builds this exact class from the id of the node only. A listener's failure is wrapped by the host
        // before it gets here, so none of its text can arrive this way.
        if (failure.getClass() == DeletedNodeStillHasRelationshipsException.class)
            return new NativeConstraintDiagnostic(failure.getMessage());
        if (names == null
                || failure.getClass() != ConstraintViolationTransactionFailureException.class
                || !(failure.getCause() instanceof ConstraintValidationException constraint)) return null;
        var type = constraint.getClass();
        if (type == UniquePropertyValueValidationException.class) {
            var unique = (UniquePropertyValueValidationException) constraint;
            // Its other factory accepts arbitrary Exception text. Only real index conflict data is eligible.
            if (unique.conflicts().isEmpty()
                    || unique.conflicts().stream()
                            .anyMatch(conflict -> conflict.getClass() != IndexEntryConflictException.class))
                return null;
        } else if (type != NodePropertyExistenceException.class
                && type != RelationshipPropertyExistenceException.class
                && type != PropertyTypeException.class) return null;
        // All text is regenerated from the descriptor and DBMS-owned token holders. Wrapper messages, supplied
        // token lookups, causes and diagnostic maps are ignored.
        return new NativeConstraintDiagnostic(constraint.getUserMessage(names));
    }
}
