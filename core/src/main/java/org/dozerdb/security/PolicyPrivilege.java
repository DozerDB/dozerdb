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

import java.util.*;
import org.neo4j.graphdb.Node;
import org.neo4j.internal.kernel.api.security.*;

/** A persisted grant or deny, independent of role names and immutable once admitted. */
public record PolicyPrivilege(
        PrivilegeAction action,
        Effect access,
        String scope,
        SegmentKind segment,
        Qualifier qualifier,
        ResourceKind resourceType,
        String resource) {
    public enum Effect {
        GRANTED,
        DENIED
    }

    public enum SegmentKind {
        DATABASE("database"),
        NODE("NODE"),
        RELATIONSHIP("RELATIONSHIP"),
        PROCEDURE("PROCEDURE"),
        FUNCTION("FUNCTION"),
        USER("USER"),
        SETTING("SETTING"),
        ALL_DATA("ALL DATA");

        private final String storedName;

        SegmentKind(String storedName) {
            this.storedName = storedName;
        }

        public static SegmentKind fromStored(String value) {
            return valueOf(value.toUpperCase(Locale.ROOT).replace(' ', '_'));
        }

        @Override
        public String toString() {
            return storedName;
        }
    }

    public enum ResourceKind {
        DATABASE,
        GRAPH,
        ALL_PROPERTIES,
        PROPERTY,
        ALL_LABELS,
        LABEL,
        FILE;

        public static ResourceKind fromStored(String value) {
            return valueOf(value.toUpperCase(Locale.ROOT));
        }

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** A literal asterisk stays different from the all-elements qualifier. */
    public record Qualifier(String value, boolean wildcard) {
        public Qualifier {
            Objects.requireNonNull(value);
            if (wildcard && !value.equals("*"))
                throw new IllegalArgumentException("An all-elements qualifier must use the wildcard name");
        }

        public static Qualifier all() {
            return new Qualifier("*", true);
        }

        public static Qualifier literal(String value) {
            return new Qualifier(value, false);
        }
    }

    public PolicyPrivilege {
        Objects.requireNonNull(action);
        Objects.requireNonNull(access);
        Objects.requireNonNull(scope);
        Objects.requireNonNull(segment);
        Objects.requireNonNull(qualifier);
        Objects.requireNonNull(resourceType);
        Objects.requireNonNull(resource);
        if (resourceType != ResourceKind.PROPERTY && resourceType != ResourceKind.LABEL && !resource.equals("*"))
            throw new IllegalArgumentException("Only a property or label resource has a literal name");
    }

    public boolean allProperties() {
        return Set.of(ResourceKind.ALL_PROPERTIES, ResourceKind.GRAPH, ResourceKind.DATABASE)
                .contains(resourceType);
    }

    public boolean allLabels() {
        return Set.of(ResourceKind.ALL_LABELS, ResourceKind.GRAPH, ResourceKind.DATABASE)
                .contains(resourceType);
    }

    public boolean denied() {
        return access == Effect.DENIED;
    }

    public boolean inDatabase(String database, String home) {
        return scope.equals("*")
                || scope.equals("DBMS")
                || scope.equals("HOME") && database.equals(home)
                || scope.equals(database);
    }

    public boolean covers(PrivilegeAction requested) {
        // DENY MATCH on named properties hides only those values. Only its wildcard
        // property resource also denies traversal; a partial MATCH grant still grants it.
        if (action == PrivilegeAction.MATCH
                && requested == PrivilegeAction.TRAVERSE
                && denied()
                && resourceType == ResourceKind.PROPERTY) return false;
        return action.satisfies(requested)
                || action == PrivilegeAction.DBMS_ACTIONS
                        && Set.of(
                                        PrivilegeAction.EXECUTE,
                                        PrivilegeAction.EXECUTE_BOOSTED,
                                        PrivilegeAction.SHOW_SETTING)
                                .contains(requested);
    }

    public static PolicyPrivilege read(Node node) {
        return new PolicyPrivilege(
                PrivilegeAction.valueOf((String) node.getProperty("action")),
                Effect.valueOf((String) node.getProperty("access")),
                (String) node.getProperty("scope"),
                SegmentKind.fromStored((String) node.getProperty("segment")),
                new Qualifier((String) node.getProperty("qualifier"), (boolean) node.getProperty("qualifierWildcard")),
                ResourceKind.fromStored((String) node.getProperty("resourceType")),
                (String) node.getProperty("resource"));
    }

    public void write(Node node) {
        node.setProperty("action", action.name());
        node.setProperty("access", access.name());
        node.setProperty("scope", scope);
        node.setProperty("segment", segment.toString());
        node.setProperty("qualifier", qualifier.value());
        node.setProperty("qualifierWildcard", qualifier.wildcard());
        node.setProperty("resourceType", resourceType.toString());
        node.setProperty("resource", resource);
    }

    public String publicAction() {
        return switch (action) {
            case CREATE_ELEMENT -> "create";
            case DELETE_ELEMENT -> "delete";
            case CREATE_RELTYPE -> "create_reltype";
            default -> action.toString();
        };
    }

    /**
     * A name in backticks as a replayable command holds it. Cypher decodes Unicode escapes once, before it reads a
     * backticked name, so each backslash is written as the escape of U+005C (which is decoded to a backslash and not
     * decoded again) and each backtick is doubled; an escape inside the name can then neither end the backticks nor
     * change the name when the command is replayed. This is the rule of Neo4j 2026.11.0's prettifier; that version's
     * {@code NameUtil.escapeBackticks} still turns an escaped backtick into a backtick and so changes the name.
     */
    public static String quote(String name) {
        return "`" + name.replace("\\", "\\u005c").replace("`", "``") + "`";
    }

    private static String glob(String value) {
        return Arrays.stream(value.split("\\.", -1))
                .map(part -> part.matches("[A-Za-z0-9_*?]+") ? part : quote(part))
                .collect(java.util.stream.Collectors.joining("."));
    }

    public String command(String role, boolean revoke) {
        return commandTarget(quote(role), revoke);
    }

    public String userCommand(boolean revoke) {
        return commandTarget("$role", revoke);
    }

    private String commandTarget(String target, boolean revoke) {
        String verb = access == Effect.GRANTED ? "GRANT" : "DENY";
        String prefix = revoke ? "REVOKE " + verb : verb;
        String suffix = (revoke ? " FROM " : " TO ") + target;
        String graphScope = scope.equals("HOME") ? "HOME GRAPH" : "GRAPH " + (scope.equals("*") ? "*" : quote(scope));
        String databaseScope =
                scope.equals("HOME") ? "HOME DATABASE" : "DATABASE " + (scope.equals("*") ? "*" : quote(scope));
        String props = " {" + (resourceType == ResourceKind.ALL_PROPERTIES ? "*" : quote(resource)) + "}";
        String elements = segment == SegmentKind.NODE ? " NODES " : " RELATIONSHIPS ";
        elements += (qualifier.wildcard() ? "*" : quote(qualifier.value()));
        String body =
                switch (action) {
                    case MATCH, READ, MERGE -> action.name() + props + " ON " + graphScope + elements;
                    case TRAVERSE -> "TRAVERSE ON " + graphScope + elements;
                    case CREATE_ELEMENT, DELETE_ELEMENT ->
                        (action == PrivilegeAction.CREATE_ELEMENT ? "CREATE" : "DELETE") + " ON " + graphScope
                                + elements;
                    case SET_PROPERTY -> "SET PROPERTY" + props + " ON " + graphScope + elements;
                    case SET_LABEL, REMOVE_LABEL ->
                        action.name().replace('_', ' ') + " "
                                + (resourceType == ResourceKind.ALL_LABELS ? "*" : quote(resource)) + " ON "
                                + graphScope;
                    case WRITE -> "WRITE ON " + graphScope;
                    case GRAPH_ACTIONS -> "ALL GRAPH PRIVILEGES ON " + graphScope;
                    case EXECUTE, EXECUTE_BOOSTED ->
                        (action == PrivilegeAction.EXECUTE ? "EXECUTE " : "EXECUTE BOOSTED ") + segment + " "
                                + glob(qualifier.value()) + " ON DBMS";
                    case EXECUTE_ADMIN -> "EXECUTE ADMIN PROCEDURES ON DBMS";
                    case SHOW_SETTING -> "SHOW SETTING " + glob(qualifier.value()) + " ON DBMS";
                    case LOAD -> "LOAD ON ALL DATA";
                    case SHOW_TRANSACTION, TERMINATE_TRANSACTION, TRANSACTION_MANAGEMENT ->
                        (action == PrivilegeAction.TRANSACTION_MANAGEMENT
                                        ? "TRANSACTION MANAGEMENT"
                                        : action.name().replace('_', ' '))
                                + " (" + (qualifier.wildcard() ? "*" : quote(qualifier.value())) + ") ON "
                                + databaseScope;
                    case ACCESS,
                            CREATE_LABEL,
                            CREATE_RELTYPE,
                            CREATE_PROPERTYKEY,
                            TOKEN,
                            INDEX,
                            CREATE_INDEX,
                            DROP_INDEX,
                            SHOW_INDEX,
                            CONSTRAINT,
                            CREATE_CONSTRAINT,
                            DROP_CONSTRAINT,
                            SHOW_CONSTRAINT,
                            DATABASE_ACTIONS,
                            START_DATABASE,
                            STOP_DATABASE -> {
                        String keyword =
                                switch (action) {
                                    case CREATE_LABEL -> "CREATE NEW NODE LABEL";
                                    case CREATE_RELTYPE -> "CREATE NEW RELATIONSHIP TYPE";
                                    case CREATE_PROPERTYKEY -> "CREATE NEW PROPERTY NAME";
                                    case TOKEN -> "NAME MANAGEMENT";
                                    case INDEX -> "INDEX MANAGEMENT";
                                    case CONSTRAINT -> "CONSTRAINT MANAGEMENT";
                                    case DATABASE_ACTIONS -> "ALL DATABASE PRIVILEGES";
                                    case START_DATABASE -> "START";
                                    case STOP_DATABASE -> "STOP";
                                    default -> action.name().replace('_', ' ');
                                };
                        yield keyword + " ON " + databaseScope;
                    }
                    case ALTER_DATABASE, SET_DATABASE_ACCESS, SET_DEFAULT_LANGUAGE, ALTER_DATABASE_OPTIONS ->
                        (action == PrivilegeAction.SET_DEFAULT_LANGUAGE
                                        ? "SET DATABASE DEFAULT LANGUAGE"
                                        : action.name().replace('_', ' '))
                                + " ON " + (scope.equals("DBMS") ? "DBMS" : databaseScope);
                    case DBMS_ACTIONS -> "ALL DBMS PRIVILEGES ON DBMS";
                    default -> action.name().replace('_', ' ') + " ON DBMS";
                };
        return prefix + " " + body + suffix;
    }
}
