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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.neo4j.logging.log4j.Neo4jMapMessage;

/** Documented security fields plus a separately versioned DozerDB extension. */
final class PolicyAuditMessage extends Neo4jMapMessage {
    private final String text;

    PolicyAuditMessage(Map<String, Object> event) {
        super(8);
        String actor = value(event, "executingUser");
        String authenticated = value(event, "authenticatedUser");
        String action = value(event, "action");
        String id = value(event, "id");
        String message = "action=" + action + " eventId=" + id + " policyRevision=" + event.get("revision")
                + " outcome=" + value(event, "outcome") + " targets=" + list(event.get("targets"))
                // The account an upgrade kept as an administrator is named, so the line can be acted on.
                + (event.containsKey("account") ? " account=" + value(event, "account") : "")
                // So is the stored home database an upgrade found in effect.
                + (event.containsKey("homeDatabase") ? " homeDatabase=" + value(event, "homeDatabase") : "");
        text = "[" + (actor.equals(authenticated) ? actor : authenticated + ":" + actor) + "]: " + message;
        with("type", "security");
        with("source", value(event, "source"));
        with("database", value(event, "database"));
        with("authenticatedUser", authenticated);
        with("executingUser", actor);
        with("message", message);
        var extension = new LinkedHashMap<String, Object>();
        for (String field : List.of(
                "schemaVersion",
                "eventTime",
                "serverId",
                "distributionVersion",
                "action",
                "actor",
                "resources",
                "changes",
                "targets",
                "outcome",
                "reason",
                "provider",
                "principalId",
                "authenticatedPrincipalId",
                "connectionId",
                "queryId",
                "transactionId")) extension.put(field, list(event.getOrDefault(field, "unknown")));
        extension.put("eventId", id);
        extension.put("policyRevision", event.get("revision"));
        with("dozerdb", extension);
    }

    /** Arrays are rendered as lists, in the text and in the structured layout alike. */
    private static Object list(Object value) {
        return value instanceof String[] values ? List.of(values) : value;
    }

    private static String value(Map<String, Object> event, String key) {
        return (String) event.getOrDefault(key, "unknown");
    }

    @Override
    protected void formatAsString(StringBuilder target) {
        target.append(text);
    }
}
