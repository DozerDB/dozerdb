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

import java.util.regex.Pattern;
import org.neo4j.internal.helpers.Strings;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.logging.log4j.Neo4jMapMessage;

/**
 * A security log line in Neo4j's own form, {@code [user]: message} (or {@code [authenticated:executing]: message}
 * under impersonation), with the fields Neo4j gives its structured layout: {@code type}, {@code source},
 * {@code database}, {@code executingUser}, {@code authenticatedUser} and {@code message}.
 *
 * <p>The line differs from Neo4j's in one respect: after Neo4j's own escaping of a user name (quotes, the
 * backslash, tab and line break) and its folding of line breaks in the message, {@link OperatorText} escapes the
 * characters that would still change how the line reads. A literal backslash in a name is doubled by Neo4j's
 * escaping before that, so in the plain line an escaped character cannot be taken for name text.
 *
 * <p>Written for DozerDB after the form of Neo4j Community's {@code AbstractSecurityLog.SecurityLogLine}
 * (community/kernel-api, 5.26.35), which is not accessible from here; it uses Neo4j's {@code Strings.escape}. The
 * upstream watchlist has the row to recheck on an upgrade.
 */
final class OperatorLine extends Neo4jMapMessage {
    private static final Pattern LINE_BREAKS = Pattern.compile("\\R+");
    private final String text;

    /** A line of a session on a database. */
    OperatorLine(SecurityContext context, String message) {
        this(
                context.connectionInfo(),
                context.database(),
                context.subject().executingUser(),
                context.subject().authenticatedUser(),
                message);
    }

    /** A line of a login, which has no database yet. */
    OperatorLine(LoginContext context, String message) {
        this(
                context.connectionInfo(),
                null,
                context.subject().executingUser(),
                context.subject().authenticatedUser(),
                message);
    }

    private OperatorLine(
            ClientConnectionInfo connection, String database, String executing, String authenticated, String message) {
        super(7);
        String shown = OperatorText.escape(LINE_BREAKS.matcher(message).replaceAll(" "));
        with("type", "security");
        with("source", connection == null ? "" : connection.asConnectionDetails());
        if (database != null) with("database", database);
        if (executing != null && !executing.isEmpty()) with("executingUser", OperatorText.escape(executing));
        if (authenticated != null && !authenticated.isEmpty())
            with("authenticatedUser", OperatorText.escape(authenticated));
        with("message", shown);
        var line = new StringBuilder();
        if (executing != null && !executing.isEmpty())
            line.append('[')
                    .append(
                            executing.equals(authenticated)
                                    ? name(executing)
                                    : name(authenticated) + ":" + name(executing))
                    .append("]: ");
        text = line.append(shown).toString();
    }

    private static String name(String user) {
        return OperatorText.escape(Strings.escape(user));
    }

    @Override
    protected void formatAsString(StringBuilder target) {
        target.append(text);
    }
}
