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

import static org.neo4j.internal.kernel.api.security.PrivilegeAction.*;

import java.net.InetAddress;
import java.net.URI;
import java.util.*;
import java.util.function.*;
import org.dozerdb.security.PolicyPrivilege.SegmentKind;
import org.neo4j.internal.kernel.api.*;
import org.neo4j.internal.kernel.api.security.*;
import org.neo4j.internal.kernel.api.security.LoginContext.IdLookup;
import org.neo4j.storageengine.api.PropertySelection;

/** Immutable operation checks. Explicit denies take precedence across every assigned role. */
final class NativeAccessMode implements AccessMode {
    private final NativePolicy.Snapshot policy;
    private final IdLookup lookup;
    private final String database;
    private final String home;

    NativeAccessMode(NativePolicy.Snapshot policy, IdLookup lookup, String database, String home) {
        this.policy = policy;
        this.lookup = lookup;
        this.database = database;
        this.home = home;
    }

    private PermissionState permission(PrivilegeAction action, Predicate<PolicyPrivilege> matches) {
        return policy.permission(action, database, home, matches);
    }

    private boolean allowed(PrivilegeAction action, Predicate<PolicyPrivilege> matches) {
        return permission(action, matches) == PermissionState.EXPLICIT_GRANT;
    }

    private boolean graphSegment(PolicyPrivilege p, SegmentKind kind) {
        return p.segment().equals(kind) || p.segment().equals(SegmentKind.DATABASE);
    }

    private boolean node(PolicyPrivilege p, int[] labels) {
        return graphSegment(p, SegmentKind.NODE)
                && (p.qualifier().wildcard()
                        || Arrays.stream(labels)
                                .anyMatch(id -> id >= 0
                                        && id == lookup.getLabelId(p.qualifier().value())));
    }

    private boolean relation(PolicyPrivilege p, int type) {
        return graphSegment(p, SegmentKind.RELATIONSHIP)
                && (p.qualifier().wildcard()
                        || type >= 0
                                && type == lookup.getRelTypeId(p.qualifier().value()));
    }

    private boolean property(PolicyPrivilege p, int key) {
        return p.allProperties() || key >= 0 && key == lookup.getPropertyKeyId(p.resource());
    }

    private boolean all(PrivilegeAction action, SegmentKind kind, boolean properties) {
        // Shortcut only when the whole domain is granted and no narrower deny could hide data.
        boolean grant = false;
        for (var p : policy.privileges())
            if (p.covers(action) && p.inDatabase(database, home) && graphSegment(p, kind)) {
                if (p.denied()) return false;
                if (p.qualifier().wildcard() && (!properties || p.allProperties())) grant = true;
            }
        return grant;
    }

    private boolean nodes(PrivilegeAction action, int[] labels) {
        return allowed(action, p -> node(p, labels));
    }

    private boolean rel(PrivilegeAction action, int type) {
        return allowed(action, p -> relation(p, type));
    }

    private boolean readNode(int[] labels, int key) {
        return allowed(READ, p -> node(p, labels) && property(p, key));
    }

    private boolean readRel(int type, int key) {
        return allowed(READ, p -> relation(p, type) && property(p, key));
    }

    private PermissionState database(PrivilegeAction action) {
        return permission(action, p -> p.segment().equals(SegmentKind.DATABASE));
    }

    private PermissionState execute(PrivilegeAction action, SegmentKind kind, int id, Function<String, int[]> ids) {
        return permission(
                action,
                p -> (p.segment().equals(kind) || p.action() == DBMS_ACTIONS)
                        && (p.qualifier().wildcard()
                                || Arrays.stream(ids.apply(p.qualifier().value()))
                                        .anyMatch(candidate -> candidate == id)));
    }

    @Override
    public boolean allowsWrites() {
        return policy.privileges().stream()
                .anyMatch(p -> !p.denied()
                        && p.inDatabase(database, home)
                        && (p.covers(CREATE_ELEMENT)
                                || p.covers(DELETE_ELEMENT)
                                || p.covers(SET_PROPERTY)
                                || p.covers(SET_LABEL)
                                || p.covers(REMOVE_LABEL)));
    }

    @Override
    public PermissionState allowsTokenCreates(PrivilegeAction action) {
        return database(action);
    }

    @Override
    public boolean allowsSchemaWrites() {
        return allowsSchemaWrites(CREATE_INDEX) == PermissionState.EXPLICIT_GRANT
                || allowsSchemaWrites(DROP_INDEX) == PermissionState.EXPLICIT_GRANT
                || allowsSchemaWrites(CREATE_CONSTRAINT) == PermissionState.EXPLICIT_GRANT
                || allowsSchemaWrites(DROP_CONSTRAINT) == PermissionState.EXPLICIT_GRANT;
    }

    @Override
    public PermissionState allowsSchemaWrites(PrivilegeAction action) {
        return database(action);
    }

    @Override
    public boolean allowsShowIndex() {
        return database(SHOW_INDEX) == PermissionState.EXPLICIT_GRANT;
    }

    @Override
    public boolean allowsShowConstraint() {
        return database(SHOW_CONSTRAINT) == PermissionState.EXPLICIT_GRANT;
    }

    @Override
    public boolean allowsShowOntology() {
        // No command grants SHOW ONTOLOGY alone (NativeRolePolicy.validateAction); it comes with the privileges that
        // PrivilegeAction.satisfies puts above it, as ALL DATABASE PRIVILEGES does.
        return database(SHOW_ONTOLOGY) == PermissionState.EXPLICIT_GRANT;
    }

    @Override
    public boolean allowsTraverseAllLabels() {
        return all(TRAVERSE, SegmentKind.NODE, false);
    }

    @Override
    public boolean allowsTraverseAllNodesWithLabel(int label) {
        // A label scan may encounter additional labels. A deny on any of those labels
        // requires the per-node check rather than a shortcut based only on the scan label.
        return policy.privileges().stream()
                        .noneMatch(p -> p.denied()
                                && p.covers(TRAVERSE)
                                && p.inDatabase(database, home)
                                && graphSegment(p, SegmentKind.NODE))
                && nodes(TRAVERSE, new int[] {label});
    }

    @Override
    public boolean disallowsTraverseLabel(int label) {
        return permission(TRAVERSE, p -> node(p, new int[] {label})) == PermissionState.EXPLICIT_DENY;
    }

    @Override
    public boolean hasNoTraverseNodePrivilege() {
        return policy.privileges().stream()
                .noneMatch(p -> !p.denied()
                        && p.covers(TRAVERSE)
                        && p.inDatabase(database, home)
                        && graphSegment(p, SegmentKind.NODE));
    }

    @Override
    public boolean allowsTraverseNode(int... labels) {
        // Kernel count shortcuts pass ANY_LABEL, not an actual node label set.
        // A wildcard grant cannot bypass narrower traversal denies in that domain.
        return labels.length == 1 && labels[0] == org.neo4j.token.api.TokenConstants.ANY_LABEL
                ? allowsTraverseAllLabels()
                : nodes(TRAVERSE, labels);
    }

    @Override
    public boolean hasApplicableTraverseNodeAllowPropertyRules(int label) {
        return false;
    }

    @Override
    public boolean allowsTraverseNode(LabelsSupplier labels, SelectedPropertiesProvider properties) {
        return allowsTraverseNode(labels.getLabels().all());
    }

    @Override
    public boolean allowsTraverseAllRelTypes() {
        return all(TRAVERSE, SegmentKind.RELATIONSHIP, false);
    }

    @Override
    public boolean allowsTraverseRelType(int type) {
        return type == org.neo4j.token.api.TokenConstants.ANY_RELATIONSHIP_TYPE
                ? allowsTraverseAllRelTypes()
                : rel(TRAVERSE, type);
    }

    @Override
    public boolean allowsTraverseAllRelsWithType(int type) {
        return allowsTraverseAllLabels() && allowsTraverseRelType(type);
    }

    @Override
    public boolean disallowsTraverseRelType(int type) {
        return permission(TRAVERSE, p -> relation(p, type)) == PermissionState.EXPLICIT_DENY;
    }

    @Override
    public boolean hasApplicableTraverseRelAllowPropertyRules(int type) {
        return false;
    }

    @Override
    public boolean allowsTraverseRelationship(int type, SelectedPropertiesProvider properties) {
        return allowsTraverseRelType(type);
    }

    @Override
    public boolean allowsReadNodeProperties(
            LabelsSupplier labels, int[] keys, Supplier<SelectedPropertiesProvider> properties) {
        return Arrays.stream(keys).allMatch(key -> readNode(labels.getLabels().all(), key));
    }

    @Override
    public IntPredicate allowedToReadNodeProperties(
            LabelsSupplier labels, Supplier<SelectedPropertiesProvider> properties, PropertySelection selection) {
        return key -> readNode(labels.getLabels().all(), key);
    }

    @Override
    public boolean allowsTraverseAndReadAllMatchingNodeProperties(int[] labels, int[] keys) {
        return all(TRAVERSE, SegmentKind.NODE, false) && all(READ, SegmentKind.NODE, true);
    }

    @Override
    public boolean allowsTraverseAndReadAllMatchingRelProperties(int[] types, int[] keys) {
        return allowsTraverseAllLabels()
                && all(TRAVERSE, SegmentKind.RELATIONSHIP, false)
                && all(READ, SegmentKind.RELATIONSHIP, true);
    }

    @Override
    public boolean allowsReadRelProperties(
            RelTypeSupplier type, int[] keys, Supplier<SelectedPropertiesProvider> properties) {
        return Arrays.stream(keys).allMatch(key -> readRel(type.getRelType(), key));
    }

    @Override
    public IntPredicate allowedToReadRelationshipProperties(
            RelTypeSupplier type, Supplier<SelectedPropertiesProvider> properties, PropertySelection selection) {
        return key -> readRel(type.getRelType(), key);
    }

    @Override
    public boolean allowsSeePropertyKeyToken(int key) {
        return allowed(READ, p -> property(p, key));
    }

    private PermissionState procedurePermission(PrivilegeAction action, int id) {
        var named = execute(action, SegmentKind.PROCEDURE, id, lookup::getProcedureIds);
        // The grouped privilege supplies both rights only for registered admin procedures.
        // combine retains any explicit deny, whether named or grouped.
        return Arrays.stream(lookup.getAdminProcedureIds()).anyMatch(candidate -> candidate == id)
                ? named.combine(database(EXECUTE_ADMIN))
                : named;
    }

    @Override
    public PermissionState allowsExecuteProcedure(int id) {
        return procedurePermission(EXECUTE, id);
    }

    @Override
    public PermissionState allowExecuteAdminProcedures() {
        return database(EXECUTE_ADMIN);
    }

    @Override
    public PermissionState shouldBoostProcedure(int id) {
        return procedurePermission(EXECUTE_BOOSTED, id);
    }

    @Override
    public PermissionState allowsExecuteFunction(int id) {
        return execute(EXECUTE, SegmentKind.FUNCTION, id, lookup::getFunctionIds);
    }

    @Override
    public PermissionState shouldBoostFunction(int id) {
        return execute(EXECUTE_BOOSTED, SegmentKind.FUNCTION, id, lookup::getFunctionIds);
    }

    @Override
    public PermissionState allowsExecuteAggregatingFunction(int id) {
        return execute(EXECUTE, SegmentKind.FUNCTION, id, lookup::getAggregatingFunctionIds);
    }

    @Override
    public PermissionState shouldBoostAggregatingFunction(int id) {
        return execute(EXECUTE_BOOSTED, SegmentKind.FUNCTION, id, lookup::getAggregatingFunctionIds);
    }

    @Override
    public PermissionState allowsShowSetting(String setting) {
        return permission(
                SHOW_SETTING,
                p -> p.qualifier().wildcard() || glob(p.qualifier().value(), setting));
    }

    private static boolean glob(String pattern, String value) {
        var expression = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char character = pattern.charAt(i);
            expression.append(
                    character == '*'
                            ? ".*"
                            : character == '?' ? "." : java.util.regex.Pattern.quote(String.valueOf(character)));
        }
        return value.matches(expression.toString());
    }

    private boolean label(PolicyPrivilege p, int id) {
        return p.allLabels() || id >= 0 && lookup.getLabelId(p.resource()) == id;
    }

    @Override
    public boolean allowsSetLabel(int id) {
        return allowed(SET_LABEL, p -> label(p, id));
    }

    @Override
    public boolean allowsRemoveLabel(int id) {
        return allowed(REMOVE_LABEL, p -> label(p, id));
    }

    @Override
    public boolean allowsCreateNode(int[] labels) {
        return labels == null || labels.length == 0
                ? nodes(CREATE_ELEMENT, new int[0])
                : Arrays.stream(labels).allMatch(label -> nodes(CREATE_ELEMENT, new int[] {label}));
    }

    @Override
    public boolean allowsDeleteNode(Supplier<TokenSet> labels) {
        return nodes(DELETE_ELEMENT, labels.get().all());
    }

    @Override
    public boolean allowsCreateRelationship(int type) {
        return rel(CREATE_ELEMENT, type);
    }

    @Override
    public boolean allowsDeleteRelationship(int type) {
        return rel(DELETE_ELEMENT, type);
    }

    @Override
    public boolean allowsSetProperty(LabelsSupplier labels, int key) {
        return allowed(SET_PROPERTY, p -> node(p, labels.getLabels().all()) && property(p, key));
    }

    @Override
    public boolean allowsSetProperty(RelTypeSupplier type, int key) {
        return allowed(SET_PROPERTY, p -> relation(p, type.getRelType()) && property(p, key));
    }

    @Override
    public PermissionState allowsLoadAllData() {
        return permission(LOAD, p -> p.segment().equals(SegmentKind.ALL_DATA));
    }

    @Override
    public PermissionState allowsLoadUri(URI uri, InetAddress address) {
        return allowsLoadAllData();
    }

    @Override
    public String name() {
        return "Native policy revision " + policy.revision();
    }

    @Override
    public Set<String> roles() {
        return policy.roles();
    }
}
