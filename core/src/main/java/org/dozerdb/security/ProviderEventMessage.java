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
import java.util.Map;
import org.neo4j.logging.log4j.Neo4jMapMessage;

final class ProviderEventMessage extends Neo4jMapMessage {
    private final String text;

    ProviderEventMessage(Map<String, Object> event) {
        super(7);
        String message = "action=" + event.get("action") + " eventId=" + event.get("id") + " outcome="
                + event.get("outcome") + " reason=" + event.get("reason");
        for (String field : new String[] {
            "attemptedUser",
            "provider",
            "database",
            "source",
            "connectionId",
            "processId",
            "sequence",
            "eventTime",
            "serverId",
            "principalId",
            "authenticatedPrincipalId",
            "effectiveRoles",
            "effectiveRoleCount",
            "effectiveRolesComplete",
            "deliveryAttempt",
            "droppedBeforeAppend",
            "firstGapSequence",
            "lastGapSequence"
        }) message += " " + field + "=" + event.get(field);
        message += " policyRevision=" + event.get("revision");
        with("type", "security");
        for (String field : new String[] {"source", "database", "authenticatedUser", "executingUser"})
            with(field, event.get(field));
        with("message", message);
        var extension = new LinkedHashMap<>(event);
        extension.put("eventId", extension.remove("id"));
        extension.put("policyRevision", extension.remove("revision"));
        extension.put("durability", "LOGGER_APPEND_ONLY");
        with("dozerdb", extension);
        text = "[" + event.get("authenticatedUser") + ":" + event.get("executingUser") + "]: " + message;
    }

    @Override
    protected void formatAsString(StringBuilder target) {
        target.append(text);
    }
}
