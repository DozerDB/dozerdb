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

import java.util.Arrays;
import java.util.Locale;
import org.neo4j.common.EntityType;
import org.neo4j.common.TokenNameLookup;
import org.neo4j.gqlstatus.ErrorGqlStatusObject;
import org.neo4j.gqlstatus.ErrorGqlStatusObjectImplementation;
import org.neo4j.gqlstatus.GqlParams;
import org.neo4j.gqlstatus.GqlStatusInfoCodes;
import org.neo4j.internal.kernel.api.exceptions.ConstraintViolationTransactionFailureException;
import org.neo4j.internal.kernel.api.exceptions.DeletedNodeStillHasRelationshipsException;
import org.neo4j.internal.kernel.api.exceptions.schema.ConstraintValidationException;
import org.neo4j.kernel.api.exceptions.index.IndexEntryConflictException;
import org.neo4j.kernel.api.exceptions.schema.*;

/** Recreates pinned native constraint explanations, never callback exception trees. */
record NativeConstraintDiagnostic(String message, ErrorGqlStatusObject gql) {
    /**
     * Neo4j's own type with the regenerated text. The kernel's exception mapping, Cypher's batches and Bolt tell a
     * constraint refusal by it.
     */
    private static final class Refusal extends ConstraintViolationTransactionFailureException {
        Refusal(ErrorGqlStatusObject gql, String message) {
            super(gql, message);
        }
    }

    ConstraintViolationTransactionFailureException refusal() {
        return new Refusal(gql, message);
    }

    /** The same status in a type that Cypher does not repeat, for a transaction whose protected action already ran. */
    org.neo4j.graphdb.TransactionFailureException afterProtectedAction(String outcome) {
        return new org.neo4j.graphdb.TransactionFailureException(
                gql, outcome + " " + message, org.neo4j.kernel.api.exceptions.Status.Schema.ConstraintValidationFailed);
    }

    static NativeConstraintDiagnostic capture(Throwable failure, TokenNameLookup names) {
        // The factories of this exact class take no text, only the id of the node.
        if (failure.getClass() == DeletedNodeStillHasRelationshipsException.class)
            return new NativeConstraintDiagnostic(
                    failure.getMessage(),
                    ErrorGqlStatusObjectImplementation.from(GqlStatusInfoCodes.STATUS_G1001)
                            .build());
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
            var reasons = unique.conflicts().stream()
                    .map(conflict -> conflict.getUserMessage(names))
                    .toList();
            return new NativeConstraintDiagnostic(
                    String.join(System.lineSeparator(), reasons),
                    ErrorGqlStatusObjectImplementation.from(GqlStatusInfoCodes.STATUS_22N79)
                            .withParam(GqlParams.ListParam.reasonList, reasons)
                            .build());
        }
        GqlStatusInfoCodes code;
        if (type == NodePropertyExistenceException.class || type == RelationshipPropertyExistenceException.class)
            code = GqlStatusInfoCodes.STATUS_22N77;
        else if (type == PropertyTypeException.class) code = GqlStatusInfoCodes.STATUS_22N78;
        else if (type == NodeLabelExistenceMissingLabelException.class) code = GqlStatusInfoCodes.STATUS_22NB3;
        else if (type == RelationshipEndpointLabelMissingLabelException.class) code = GqlStatusInfoCodes.STATUS_22NB4;
        else return null;
        var source = constraint.gqlStatusObject();
        if (source == null
                || source.getClass() != ErrorGqlStatusObjectImplementation.class
                || !source.gqlStatus().equals(code.getStatusString())) return null;
        var original = (ErrorGqlStatusObjectImplementation) source;
        var rebuilt = ErrorGqlStatusObjectImplementation.from(code);
        var descriptor = constraint.constraint();
        var schema = descriptor.schema();
        // Only numeric entity references come from the native factory's GQL object. All text is regenerated from
        // the descriptor and DBMS-owned token holders. Supplied token lookups, causes and diagnostic maps are ignored.
        if (code == GqlStatusInfoCodes.STATUS_22NB4) {
            var endpoint = descriptor.asRelationshipEndpointLabelConstraint();
            rebuilt.withParam(GqlParams.NumberParam.entityId1, entityId(original, GqlParams.NumberParam.entityId1))
                    .withParam(GqlParams.NumberParam.entityId2, entityId(original, GqlParams.NumberParam.entityId2))
                    .withParam(GqlParams.StringParam.relType, names.relationshipTypeGetName(schema.getRelTypeId()))
                    .withParam(
                            GqlParams.StringParam.endpointType,
                            endpoint.endpointType().name().toLowerCase(Locale.ROOT))
                    .withParam(GqlParams.StringParam.label, names.labelGetName(endpoint.endpointLabelId()));
        } else {
            rebuilt.withParam(GqlParams.NumberParam.entityId, entityId(original, GqlParams.NumberParam.entityId))
                    .withParam(
                            GqlParams.StringParam.entityType,
                            schema.entityType().name());
            if (code == GqlStatusInfoCodes.STATUS_22NB3) {
                var label = descriptor.asNodeLabelExistenceConstraint();
                rebuilt.withParam(GqlParams.StringParam.tokenType1, "label")
                        .withParam(GqlParams.StringParam.token1, names.labelGetName(label.schemaLabelId()))
                        .withParam(GqlParams.StringParam.tokenType2, "label")
                        .withParam(GqlParams.StringParam.token2, names.labelGetName(label.requiredLabelId()));
            } else {
                boolean node = schema.entityType() == EntityType.NODE;
                rebuilt.withParam(GqlParams.StringParam.tokenType, node ? "label" : "type")
                        .withParam(
                                GqlParams.StringParam.token,
                                node
                                        ? names.labelGetName(schema.getLabelId())
                                        : names.relationshipTypeGetName(schema.getRelTypeId()));
                if (code == GqlStatusInfoCodes.STATUS_22N77)
                    rebuilt.withParam(
                            GqlParams.ListParam.propKeyList,
                            Arrays.stream(schema.getPropertyIds())
                                    .mapToObj(names::propertyKeyGetName)
                                    .toList());
                else
                    rebuilt.withParam(GqlParams.StringParam.propKey, names.propertyKeyGetName(schema.getPropertyId()))
                            .withParam(
                                    GqlParams.StringParam.valueType,
                                    descriptor
                                            .asPropertyTypeConstraint()
                                            .propertyType()
                                            .userDescription());
            }
        }
        return new NativeConstraintDiagnostic(constraint.getUserMessage(names), rebuilt.build());
    }

    private static long entityId(ErrorGqlStatusObjectImplementation source, GqlParams.NumberParam key) {
        var value = source.getParamValue(key);
        if (value instanceof Long || value instanceof Integer) return ((Number) value).longValue();
        throw new IllegalArgumentException("Native constraint entity reference unavailable");
    }
}
