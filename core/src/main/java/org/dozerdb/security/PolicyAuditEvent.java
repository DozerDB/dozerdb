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

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Properties;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.impl.coreapi.TransactionImpl;

/**
 * Versioned, allowlisted policy events for the security log. Query text, parameters and credential values never
 * enter this contract.
 */
final class PolicyAuditEvent {
    private static final String DISTRIBUTION = distributionVersion();

    /** Version 2 has no replay or delivery fields: an event is written once, when its transaction has committed. */
    static final long SCHEMA_VERSION = 2L;

    /** The most the change descriptions of one event may hold, in UTF-8 bytes; the rest is cut. */
    private static final long MAX_CHANGE_BYTES = 262144;

    private PolicyAuditEvent() {}

    /**
     * @param unauthenticated whether the change was made by no user (startup, migration, a restore, or a client
     *     while authentication is disabled); {@code actor} then names that origin, never a user
     */
    static void complete(
            Map<String, Object> event, Transaction tx, String actor, boolean unauthenticated, String serverId) {
        event.put("schemaVersion", SCHEMA_VERSION);
        event.put(
                "eventTime", Instant.ofEpochMilli((long) event.get("timestamp")).toString());
        event.put("serverId", serverId);
        event.put("distributionVersion", DISTRIBUTION);
        event.put("database", "system");
        event.put("resources", new String[] {"native-policy"});
        event.put("changes", new String[0]);
        event.put("reason", "POLICY_COMMIT");
        event.put("queryId", "unknown");
        var kernel = ((TransactionImpl) tx).kernelTransaction();
        event.put("transactionId", "system-transaction-" + kernel.getTransactionSequenceNumber());
        try (var statement = kernel.acquireStatement()) {
            if (statement instanceof org.neo4j.kernel.impl.api.KernelStatement current)
                current.queryRegistry()
                        .executingQuery()
                        .ifPresent(query -> event.put("queryId", "query-" + query.id()));
        }
        attribute(event, tx, kernel.securityContext(), actor, unauthenticated);
    }

    /**
     * Who made the change. The origin comes from the caller, never from the actor's name: a user may be named
     * like one of the origins that are not users.
     */
    static void attribute(
            Map<String, Object> event, Transaction tx, SecurityContext context, String actor, boolean unauthenticated) {
        var user = unauthenticated ? null : tx.findNode(NativePolicy.USER, "name", actor);
        var external = context instanceof CredentialProvenance provenance ? provenance.authenticatedIdentity() : null;
        String principal = external != null
                ? external.principalId()
                : context instanceof NativeSecurityProvider.Context nativeContext
                        ? nativeContext.principalId()
                        : user == null ? "unknown" : (String) user.getProperty("id");
        event.put("actor", safe(actor));
        event.put("executingUser", safe(actor));
        String authenticated = context.subject().authenticatedUser();
        event.put("authenticatedUser", safe(authenticated.isEmpty() ? actor : authenticated));
        event.put("principalId", principal);
        event.put("authenticatedPrincipalId", principal);
        event.put("provider", external != null ? external.provider() : unauthenticated ? actor : "native");
        var connection = context.connectionInfo();
        event.put("connectionId", safe(connection.connectionId()));
        // Do not copy the connection's client-supplied user-agent or arbitrary URI/query fields.
        event.put("source", safe(connection.protocol()) + " " + safe(connection.clientAddress()));
    }

    static void describeChanges(Map<String, Object> event, org.neo4j.graphdb.event.TransactionData data) {
        var actions = new java.util.TreeSet<String>(java.util.List.of(((String) event.get("action")).split(",")));
        var changes = new java.util.TreeSet<String>();
        var created = new java.util.HashSet<Node>();
        for (var node : data.createdNodes()) {
            created.add(node);
            if (node.hasLabel(NativePolicy.USER))
                changes.add("created userId=" + node.getProperty("id") + " name="
                        + safe((String) node.getProperty("name")));
            if (node.hasLabel(NativePolicy.ROLE))
                changes.add("created roleId=" + node.getProperty("id") + " name="
                        + safe((String) node.getProperty("name")));
            if (node.hasLabel(NativeRolePolicy.PRIVILEGE)) {
                changes.add(privilege("assigned", node.getAllProperties()));
                if (node.getProperty("access").equals("DENIED")) actions.add("DENY_PRIVILEGE");
            }
        }
        for (var property : data.assignedNodeProperties()) {
            var node = property.entity();
            if (data.isDeleted(node) || created.contains(node)) continue;
            if (node.hasLabel(NativePolicy.USER)) {
                String action = userAction(property.key(), false);
                if (action != null) {
                    actions.add(action);
                    changes.add("userId=" + node.getProperty("id") + " field=" + property.key()
                            + (property.key().equals("credentials")
                                    ? ""
                                    : " value=" + safe(String.valueOf(property.value()))));
                }
            } else if (node.hasLabel(NativePolicy.ROLE) && property.key().equals("name")) {
                actions.add("RENAME_ROLE");
                changes.add("roleId=" + node.getProperty("id") + " name=" + safe((String) property.value()));
            }
        }
        var removed = new java.util.HashMap<Node, java.util.Map<String, Object>>();
        for (var property : data.removedNodeProperties()) {
            if (data.isDeleted(property.entity()))
                removed.computeIfAbsent(property.entity(), ignored -> new java.util.HashMap<>())
                        .put(property.key(), property.previouslyCommittedValue());
            else if (property.entity().hasLabel(NativePolicy.USER)) {
                String action = userAction(property.key(), true);
                if (action != null) {
                    actions.add(action);
                    changes.add("userId=" + property.entity().getProperty("id") + " removedField=" + property.key());
                }
            }
        }
        for (var label : data.removedLabels()) {
            var fields = removed.get(label.node());
            if (fields == null) continue;
            if (label.label().equals(NativeRolePolicy.PRIVILEGE)) changes.add(privilege("removed", fields));
            if (label.label().equals(NativePolicy.USER)) changes.add("removed userId=" + fields.get("id"));
            if (label.label().equals(NativePolicy.ROLE)) changes.add("removed roleId=" + fields.get("id"));
        }
        for (var link : data.createdRelationships())
            if (link.isType(NativePolicy.MEMBER))
                changes.add("granted membership userId=" + link.getStartNode().getProperty("id") + " roleId="
                        + link.getEndNode().getProperty("id"));
        for (var link : data.deletedRelationships())
            if (link.isType(NativePolicy.MEMBER)) {
                var user = link.getStartNode();
                var role = link.getEndNode();
                changes.add("removed membership userId="
                        + (data.isDeleted(user) ? removed.get(user).get("id") : user.getProperty("id")) + " roleId="
                        + (data.isDeleted(role) ? removed.get(role).get("id") : role.getProperty("id")));
            }
        event.put("action", String.join(",", actions));
        // A security log line never refuses the change: descriptions beyond the bound are cut, and marked.
        var kept = new java.util.ArrayList<String>();
        long bytes = 0;
        for (String change : changes) {
            bytes += change.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes > MAX_CHANGE_BYTES) {
                kept.add("[truncated]");
                break;
            }
            kept.add(change);
        }
        event.put("changes", kept.toArray(String[]::new));
    }

    private static String userAction(String property, boolean removed) {
        return switch (property) {
            case "name" -> "RENAME_USER";
            case "credentials" -> "SET_PASSWORD";
            case "passwordChangeRequired" -> "SET_PASSWORD_CHANGE_REQUIRED";
            case "suspended" -> "SET_USER_STATUS";
            case "homeDatabase" -> removed ? "REMOVE_HOME_DATABASE" : "SET_HOME_DATABASE";
            default -> null;
        };
    }

    private static String privilege(String operation, java.util.Map<String, Object> fields) {
        var text = new StringBuilder(operation + " privilege");
        for (String key : java.util.List.of(
                "id",
                "roleId",
                "action",
                "access",
                "scope",
                "segment",
                "qualifier",
                "qualifierWildcard",
                "resourceType",
                "resource"))
            text.append(" ").append(key).append("=").append(safe(String.valueOf(fields.getOrDefault(key, "unknown"))));
        return text.toString();
    }

    /** Preserve identity, bound records and escape control characters before every external renderer. */
    static String safe(String value) {
        if (value == null || value.isEmpty()) return "unknown";
        var out = new StringBuilder();
        int limit = Math.min(value.length(), SecurityEvidenceLog.FIELD_LIMIT);
        for (int i = 0; i < limit; i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || OperatorText.changesLine(c) || c == '\\')
                out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        if (value.length() > limit) out.append("[truncated]");
        return out.toString();
    }

    static String distributionVersion() {
        var properties = new Properties();
        try (var stream = PolicyAuditEvent.class.getResourceAsStream("/org/neo4j/server/dozerdb-version.properties")) {
            if (stream == null) throw new IllegalStateException("Missing distribution identity for security evidence");
            properties.load(stream);
            var version = properties.getProperty("version", "").strip();
            if (version.isEmpty() || version.contains("${"))
                throw new IllegalStateException("Invalid distribution identity for security evidence");
            return version;
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read distribution identity for security evidence", failure);
        }
    }
}
