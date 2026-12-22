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

import java.util.*;
import org.dozerdb.security.PolicyPrivilege.*;
import org.neo4j.graphdb.*;
import org.neo4j.internal.kernel.api.security.PrivilegeAction;

/** Transaction-bound role operations. Only the administration runtime calls these with internal access. */
public final class NativeRolePolicy {
    static final Label PRIVILEGE = Label.label("DozerSecurityPrivilege");
    static final RelationshipType HAS_PRIVILEGE = RelationshipType.withName("DOZER_PRIVILEGE");

    /** Recorded role and privilege actions that can take rights away. */
    static final String ACTION_DROP_ROLE = "DROP_ROLE";

    static final String ACTION_REVOKE_ROLE = "REVOKE_ROLE";
    static final String ACTION_ASSIGN_PRIVILEGE = "ASSIGN_PRIVILEGE";
    static final String ACTION_REMOVE_PRIVILEGE = "REMOVE_PRIVILEGE";

    private NativeRolePolicy() {}

    public static org.neo4j.exceptions.InvalidArgumentException invalid(String message) {
        return new org.neo4j.exceptions.InvalidArgumentException(
                org.neo4j.gqlstatus.GqlHelper.get50N00("NativePolicy", message), message);
    }

    public static void validateAction(PrivilegeAction action) {
        if (action == ALTER_DATABASE_OPTIONS)
            throw invalid("Unsupported CDC database-option privilege: transaction-log enrichment is not implemented");
        if (!EnumSet.of(
                        ACCESS,
                        TRAVERSE,
                        READ,
                        MATCH,
                        WRITE,
                        MERGE,
                        GRAPH_ACTIONS,
                        CREATE_ELEMENT,
                        DELETE_ELEMENT,
                        SET_PROPERTY,
                        SET_LABEL,
                        REMOVE_LABEL,
                        TOKEN,
                        CREATE_LABEL,
                        CREATE_RELTYPE,
                        CREATE_PROPERTYKEY,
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
                        STOP_DATABASE,
                        CREATE_DATABASE,
                        DROP_DATABASE,
                        ALTER_DATABASE,
                        SET_DATABASE_ACCESS,
                        SET_DEFAULT_LANGUAGE,
                        DATABASE_MANAGEMENT,
                        SHOW_TRANSACTION,
                        TERMINATE_TRANSACTION,
                        TRANSACTION_MANAGEMENT,
                        SHOW_USER,
                        SHOW_USER_CREDENTIALS,
                        SHOW_USER_METADATA,
                        CREATE_USER,
                        RENAME_USER,
                        DROP_USER,
                        SET_PASSWORDS,
                        SET_USER_STATUS,
                        SET_USER_HOME_DATABASE,
                        ALTER_USER,
                        USER_MANAGEMENT,
                        SET_AUTH,
                        SHOW_ROLE,
                        CREATE_ROLE,
                        DROP_ROLE,
                        RENAME_ROLE,
                        ASSIGN_ROLE,
                        REMOVE_ROLE,
                        ROLE_MANAGEMENT,
                        SHOW_PRIVILEGE,
                        ASSIGN_PRIVILEGE,
                        REMOVE_PRIVILEGE,
                        PRIVILEGE_MANAGEMENT,
                        DBMS_ACTIONS,
                        EXECUTE,
                        EXECUTE_BOOSTED,
                        EXECUTE_ADMIN,
                        SHOW_SETTING,
                        LOAD)
                .contains(action)) throw invalid("Unsupported operational privilege: " + action);
    }

    public static List<Map<String, Object>> inspect(
            Transaction tx, String kind, List<String> names, boolean commands, boolean revoke) {
        return inspect(tx, kind, names, (name, role) -> member(tx, name, role), commands, revoke);
    }

    /**
     * The executing user's own privileges: those of the roles it acts with, reported under its executing name. An
     * external identity without a local user acts with its provider's roles, and a linked one with the roles its
     * authorization providers selected, which the local user's memberships alone do not describe.
     */
    public static List<Map<String, Object>> inspectCurrent(
            Transaction tx, String name, Set<String> roles, boolean commands, boolean revoke) {
        return inspect(
                tx,
                "users",
                List.of(name),
                (user, role) -> roles.contains((String) role.getProperty("name")),
                commands,
                revoke);
    }

    /** Whether the local user {@code name} holds {@code role}; every local user holds PUBLIC. */
    private static boolean member(Transaction tx, String name, Node role) {
        var user = tx.findNode(NativePolicy.USER, "name", name);
        if (user == null) return false;
        if (role.getProperty("name").equals("PUBLIC")) return true;
        try (var members = user.getRelationships(Direction.OUTGOING, NativePolicy.MEMBER)) {
            for (var member : members) if (member.getEndNode().equals(role)) return true;
        }
        return false;
    }

    private static List<Map<String, Object>> inspect(
            Transaction tx,
            String kind,
            List<String> names,
            java.util.function.BiPredicate<String, Node> holds,
            boolean commands,
            boolean revoke) {
        var result = new ArrayList<Map<String, Object>>();
        var userCommands = new LinkedHashMap<PolicyPrivilege, UserPrivilegeCommand>();
        tx.acquireReadLock(requirePolicy(tx));
        try (var roles = tx.findNodes(NativePolicy.ROLE)) {
            while (roles.hasNext()) {
                var role = roles.next();
                String roleName = (String) role.getProperty("name");
                if (kind.equals("roles") && !names.contains(roleName)) continue;
                var users = new ArrayList<String>();
                if (kind.equals("users")) {
                    for (String name : names) if (holds.test(name, role)) users.add(name);
                } else users.add(null);
                for (var privilege : privileges(role))
                    for (var user : users) {
                        var row = new HashMap<String, Object>();
                        row.put("access", privilege.access().name());
                        row.put("action", privilege.publicAction());
                        row.put(
                                "resource",
                                privilege.resourceType() == ResourceKind.PROPERTY
                                                || privilege.resourceType() == ResourceKind.LABEL
                                        ? privilege.resource()
                                        : privilege.resourceType().toString());
                        row.put("graph", privilege.scope().equals("DBMS") ? "*" : privilege.scope());
                        row.put(
                                "segment",
                                Set.of(SegmentKind.DATABASE, SegmentKind.ALL_DATA)
                                                .contains(privilege.segment())
                                        ? privilege.segment().toString()
                                        : privilege.segment() + "("
                                                + privilege.qualifier().value() + ")");
                        row.put(
                                "command",
                                kind.equals("users")
                                        ? privilege.userCommand(revoke)
                                        : privilege.command(roleName, revoke));
                        row.put("roles", List.of(roleName));
                        row.put("users", user == null ? List.of() : List.of(user));
                        row.put("role", roleName);
                        row.put("immutable", false);
                        row.put("user", user);
                        if (commands && kind.equals("users")) {
                            userCommands
                                    .computeIfAbsent(privilege, ignored -> new UserPrivilegeCommand(row))
                                    .add(roleName, user);
                        } else result.add(row);
                    }
            }
        }
        for (var command : userCommands.values()) result.add(command.toRow());
        return result;
    }

    private static final class UserPrivilegeCommand {
        private final Map<String, Object> row;
        private final SortedSet<String> roles = new TreeSet<>();
        private final SortedSet<String> users = new TreeSet<>();

        UserPrivilegeCommand(Map<String, Object> row) {
            this.row = row;
        }

        void add(String role, String user) {
            roles.add(role);
            users.add(user);
        }

        Map<String, Object> toRow() {
            row.put("roles", List.copyOf(roles));
            row.put("users", List.copyOf(users));
            return row;
        }
    }

    public static List<Map<String, Object>> roleCommands(Transaction tx, boolean withUsers, boolean all) {
        var rows = new ArrayList<Map<String, Object>>();
        tx.acquireReadLock(requirePolicy(tx));
        try (var roles = tx.findNodes(NativePolicy.ROLE)) {
            while (roles.hasNext()) {
                var role = roles.next();
                String name = (String) role.getProperty("name");
                if (name.equals("PUBLIC")) continue;
                var users = new ArrayList<String>();
                try (var links = role.getRelationships(Direction.INCOMING, NativePolicy.MEMBER)) {
                    for (var link : links)
                        users.add((String) link.getStartNode().getProperty("name"));
                }
                if (withUsers)
                    for (var user : users)
                        rows.add(Map.of(
                                "role",
                                name,
                                "member",
                                user,
                                "command",
                                "GRANT ROLE " + PolicyPrivilege.quote(name) + " TO " + PolicyPrivilege.quote(user)));
                else if (all || !users.isEmpty()) {
                    var row = new HashMap<String, Object>();
                    row.put("role", name);
                    row.put("member", null);
                    row.put("command", "CREATE ROLE " + PolicyPrivilege.quote(name));
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    public static List<Map<String, Object>> catalog() {
        var rows = new ArrayList<Map<String, Object>>();
        for (var action : PrivilegeAction.values()) {
            try {
                validateAction(action);
            } catch (org.neo4j.exceptions.InvalidArgumentException unsupported) {
                continue;
            }
            var sample = new PolicyPrivilege(
                    action, Effect.GRANTED, "*", SegmentKind.DATABASE, Qualifier.all(), ResourceKind.DATABASE, "*");
            boolean graph = GRAPH_ACTIONS.satisfies(action) || action == GRAPH_ACTIONS || action == MERGE;
            boolean db = DATABASE_ACTIONS.satisfies(action)
                    || action == DATABASE_ACTIONS
                    || TRANSACTION_MANAGEMENT.satisfies(action)
                    || action == START_DATABASE
                    || action == STOP_DATABASE;
            rows.add(Map.of(
                    "action",
                    sample.publicAction(),
                    "qualifier",
                    graph ? "ELEMENT" : action == EXECUTE || action == EXECUTE_BOOSTED ? "PROCEDURE, FUNCTION" : "*",
                    "target",
                    graph ? "GRAPH" : db ? "DATABASE" : action == LOAD ? "DATA" : "DBMS",
                    "scope",
                    graph || db ? List.of("*", "HOME", "named") : List.of("*"),
                    "description",
                    "Native " + sample.publicAction() + " privilege"));
        }
        return rows;
    }

    static List<PolicyPrivilege> privileges(Node role) {
        var values = new ArrayList<PolicyPrivilege>();
        try (var links = role.getRelationships(Direction.OUTGOING, HAS_PRIVILEGE)) {
            for (var link : links) values.add(PolicyPrivilege.read(link.getEndNode()));
        }
        return values;
    }

    public static boolean privilege(Transaction tx, String roleName, PolicyPrivilege privilege, boolean revoke) {
        lock(tx);
        var role = require(tx, roleName);
        try (var links = role.getRelationships(Direction.OUTGOING, HAS_PRIVILEGE)) {
            for (var link : links)
                if (PolicyPrivilege.read(link.getEndNode()).equals(privilege)) {
                    if (revoke) {
                        var node = link.getEndNode();
                        link.delete();
                        node.delete();
                    }
                    return revoke;
                }
        }
        if (!revoke) append(tx, role, privilege);
        return !revoke;
    }

    private static void append(Transaction tx, Node role, PolicyPrivilege value) {
        var node = tx.createNode(PRIVILEGE);
        node.setProperty("id", UUID.randomUUID().toString());
        node.setProperty("roleId", role.getProperty("id"));
        value.write(node);
        role.createRelationshipTo(node, HAS_PRIVILEGE);
    }

    static Node initializeBuiltins(Transaction tx) {
        var publicRole = create(tx, "PUBLIC");
        append(tx, publicRole, grant(ACCESS, "HOME", SegmentKind.DATABASE, ResourceKind.DATABASE));
        append(tx, publicRole, grant(EXECUTE, "DBMS", SegmentKind.PROCEDURE, ResourceKind.DATABASE));
        append(tx, publicRole, grant(EXECUTE, "DBMS", SegmentKind.FUNCTION, ResourceKind.DATABASE));
        append(tx, publicRole, grant(LOAD, "*", SegmentKind.ALL_DATA, ResourceKind.FILE));
        Node admin = null;
        for (String name : List.of("reader", "editor", "publisher", "architect", "admin")) {
            var role = create(tx, name);
            append(tx, role, grant(ACCESS, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
            append(tx, role, grant(MATCH, "*", SegmentKind.NODE, ResourceKind.ALL_PROPERTIES));
            append(tx, role, grant(MATCH, "*", SegmentKind.RELATIONSHIP, ResourceKind.ALL_PROPERTIES));
            append(tx, role, grant(SHOW_INDEX, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
            append(tx, role, grant(SHOW_CONSTRAINT, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
            if (!name.equals("reader")) append(tx, role, grant(WRITE, "*", SegmentKind.DATABASE, ResourceKind.GRAPH));
            if (Set.of("publisher", "architect", "admin").contains(name))
                append(tx, role, grant(TOKEN, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
            if (Set.of("architect", "admin").contains(name)) {
                append(tx, role, grant(INDEX, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
                append(tx, role, grant(CONSTRAINT, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
            }
            if (name.equals("admin")) {
                append(tx, role, grant(DBMS_ACTIONS, "DBMS", SegmentKind.DATABASE, ResourceKind.DATABASE));
                append(tx, role, grant(LOAD, "*", SegmentKind.ALL_DATA, ResourceKind.FILE));
                append(tx, role, grant(START_DATABASE, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
                append(tx, role, grant(STOP_DATABASE, "*", SegmentKind.DATABASE, ResourceKind.DATABASE));
                append(tx, role, grant(TRANSACTION_MANAGEMENT, "*", SegmentKind.USER, ResourceKind.DATABASE));
                admin = role;
            }
        }
        return admin;
    }

    private static PolicyPrivilege grant(
            PrivilegeAction action, String scope, SegmentKind segment, ResourceKind resource) {
        return new PolicyPrivilege(action, Effect.GRANTED, scope, segment, Qualifier.all(), resource, "*");
    }

    static void captureChanges(
            org.neo4j.graphdb.event.TransactionData data,
            NativePolicy.RecordedChanges changes,
            Map<Node, String> deletedIds) {
        var deletedRoles = new HashSet<String>();
        for (var label : data.removedLabels())
            if (label.label().equals(NativePolicy.ROLE))
                deletedRoles.add(label.node().getElementId());
        for (var node : data.createdNodes())
            if (node.hasLabel(NativePolicy.ROLE)) {
                var id = (String) node.getProperty("id");
                // Nobody holds a new role, but an external provider may already select its name.
                changes.record("CREATE_ROLE", id, NativePolicy.Reach.role(id), NativePolicy.Reach.roleName((String)
                        node.getProperty("name")));
            }
        for (var property : data.assignedNodeProperties())
            if (!data.isDeleted(property.entity()) && property.entity().hasLabel(NativePolicy.ROLE)) {
                var id = (String) property.entity().getProperty("id");
                // A changed or renamed role ends the work of its holders, under the old name and the new.
                var reach = new ArrayList<String>();
                reach.add(NativePolicy.Reach.role(id));
                if (property.key().equals("id") && property.previouslyCommittedValue() != null)
                    reach.add(NativePolicy.Reach.role((String) property.previouslyCommittedValue()));
                if (property.key().equals("name")) {
                    reach.add(NativePolicy.Reach.roleName((String) property.value()));
                    if (property.previouslyCommittedValue() != null)
                        reach.add(NativePolicy.Reach.roleName((String) property.previouslyCommittedValue()));
                }
                changes.record("ROLE_CHANGE", List.of(id), reach);
            }
        var droppedIds = new HashMap<String, String>();
        var droppedNames = new HashMap<String, String>();
        for (var property : data.removedNodeProperties())
            if (deletedRoles.contains(property.entity().getElementId())) {
                if (property.key().equals("id"))
                    droppedIds.put(property.entity().getElementId(), (String) property.previouslyCommittedValue());
                else if (property.key().equals("name"))
                    droppedNames.put(property.entity().getElementId(), (String) property.previouslyCommittedValue());
            }
        // A dropped role whose identifier cannot be read has no known reach: the change fails here.
        for (var label : data.removedLabels())
            if (label.label().equals(NativePolicy.ROLE)
                    && data.isDeleted(label.node())
                    && droppedIds.get(label.node().getElementId()) == null)
                throw new IllegalStateException("Dropped role has no stable identity");
        for (var dropped : droppedIds.entrySet()) {
            // A dropped role ends the work of its holders, and of external principals that select its name.
            var reach = new ArrayList<String>();
            reach.add(NativePolicy.Reach.role(dropped.getValue()));
            var name = droppedNames.get(dropped.getKey());
            if (name != null) reach.add(NativePolicy.Reach.roleName(name));
            changes.record(ACTION_DROP_ROLE, List.of(dropped.getValue()), reach);
        }
        for (var node : data.createdNodes())
            if (node.hasLabel(PRIVILEGE)) {
                var roleId = (String) node.getProperty("roleId");
                // A privilege of a role, granted or denied, ends the work of every holder of the role.
                changes.record(ACTION_ASSIGN_PRIVILEGE, roleId, NativePolicy.Reach.role(roleId));
            }
        var deletedPrivileges = new HashSet<String>();
        for (var label : data.removedLabels())
            if (label.label().equals(PRIVILEGE))
                deletedPrivileges.add(label.node().getElementId());
        for (var property : data.removedNodeProperties())
            if (deletedPrivileges.contains(property.entity().getElementId())
                    && property.key().equals("roleId")) {
                var roleId = (String) property.previouslyCommittedValue();
                changes.record(ACTION_REMOVE_PRIVILEGE, roleId, NativePolicy.Reach.role(roleId));
            }
        for (var relation : data.deletedRelationships())
            if (relation.isType(NativePolicy.MEMBER)) {
                var member = stableId(data, deletedIds, relation.getStartNode());
                var role = stableId(data, deletedIds, relation.getEndNode());
                // The member loses the role; its other holders keep it.
                changes.record(ACTION_REVOKE_ROLE, List.of(member, role), List.of(NativePolicy.Reach.user(member)));
            }
    }

    /** The identifier of a membership endpoint, also one deleted in the same transaction. */
    private static String stableId(
            org.neo4j.graphdb.event.TransactionData data, Map<Node, String> deletedIds, Node endpoint) {
        String id = data.isDeleted(endpoint) ? deletedIds.get(endpoint) : (String) endpoint.getProperty("id");
        if (id == null) throw new IllegalStateException("Removed membership has no stable endpoint identity");
        return id;
    }

    public static void lock(Transaction tx) {
        tx.acquireWriteLock(requirePolicy(tx));
    }

    static final String NO_POLICY_MESSAGE =
            "Role and privilege administration is not available: this installation was created with"
                    + " dbms.security.auth_enabled=false and has no security policy to administer. Set"
                    + " dbms.security.auth_enabled=true and restart to create it.";

    /**
     * The policy record every role command works under. Only an installation that has never run with
     * authentication enabled lacks it; that is the operator's configuration, so the caller is told which setting.
     */
    public static Node requirePolicy(Transaction tx) {
        var state = tx.findNode(NativePolicy.POLICY, "id", "native");
        if (state == null) throw invalid(NO_POLICY_MESSAGE);
        return state;
    }

    public static Node find(Transaction tx, String name) {
        return tx.findNode(NativePolicy.ROLE, "name", name);
    }

    public static Node require(Transaction tx, String name) {
        requirePolicy(tx);
        var role = find(tx, name);
        if (role == null) throw invalid("Role does not exist: " + name);
        return role;
    }

    public static void protectPublic(String name) {
        if (name.equals("PUBLIC"))
            throw invalid("The implicit PUBLIC role cannot be renamed, replaced, dropped or revoked");
    }

    public static Node create(Transaction tx, String name) {
        lock(tx);
        if (find(tx, name) != null) throw invalid("Role already exists: " + name);
        var role = tx.createNode(NativePolicy.ROLE);
        role.setProperty("id", UUID.randomUUID().toString());
        role.setProperty("name", name);

        return role;
    }

    public static void rename(Transaction tx, String from, String to) {
        lock(tx);
        protectPublic(from);
        protectPublic(to);
        var role = require(tx, from);
        if (find(tx, to) != null) throw invalid("Role already exists: " + to);
        role.setProperty("name", to);
    }

    /** Drops the role; false when {@code ifExists} found none to drop. */
    public static boolean drop(Transaction tx, String name, boolean ifExists) {
        lock(tx);
        protectPublic(name);
        var role = find(tx, name);
        if (role == null && ifExists) return false;
        if (role == null) throw invalid("Role does not exist: " + name);
        try (var relations = role.getRelationships()) {
            for (var r : relations) {
                var privilege = r.isType(HAS_PRIVILEGE) ? r.getEndNode() : null;
                r.delete();
                if (privilege != null) privilege.delete();
            }
        }
        role.delete();
        return true;
    }

    /** Copies the privileges of one access; false when the source has none. */
    public static boolean copy(Transaction tx, String from, String to, String access) {
        lock(tx);
        var source = require(tx, from);
        var target = require(tx, to);
        boolean copied = false;
        for (var value : privileges(source))
            if (value.access() == Effect.valueOf(access)) {
                append(tx, target, value);
                copied = true;
            }
        return copied;
    }

    public static boolean membership(Transaction tx, String roleName, String userName, boolean grant) {
        lock(tx);
        if (!grant) protectPublic(roleName);
        var role = require(tx, roleName);
        var user = tx.findNode(NativePolicy.USER, "name", userName);
        if (user == null) throw invalid("User does not exist: " + userName);
        if (roleName.equals("PUBLIC")) return false;
        // A role command on an account an upgrade kept as an administrator is the operator's review of it, also
        // when it confirms the membership the account already has.
        SecurityMigration.reviewed(requirePolicy(tx), (String) user.getProperty("id"));
        try (var relations = user.getRelationships(Direction.OUTGOING, NativePolicy.MEMBER)) {
            for (var r : relations)
                if (r.getEndNode().equals(role)) {
                    if (!grant) r.delete();
                    return !grant;
                }
        }
        if (grant) user.createRelationshipTo(role, NativePolicy.MEMBER);
        return grant;
    }
}
