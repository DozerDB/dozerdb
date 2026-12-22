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

import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.CommunitySecurityLog;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.logging.InternalLog;
import org.neo4j.logging.NullLog;

/**
 * The security log Neo4j's own code writes to.
 *
 * <p>An {@code error} is a denial: it becomes a bounded event, and its diagnostic text never enters evidence.
 * A {@code warn} or an {@code info} is one of Neo4j's own lines and goes to the security logger as Neo4j wrote it,
 * at its own level, except that {@link OperatorText} escapes what would change how the line reads (a line with a
 * user is written as an {@link OperatorLine}). Neo4j 5.26 writes one: the initial user created at first start, its
 * password already masked; nothing there warns. A {@code debug} is discarded at every level: Neo4j's debug lines
 * repeat each user name a client asks for, which is input an unauthenticated client chooses.
 */
public final class ProviderSecurityLog extends CommunitySecurityLog {
    private final CommunitySecurityLog lines;
    private final InternalLog security;
    private ProviderEvents events;

    /** @param security the security logger, for Neo4j's own {@code warn} and {@code info} lines */
    public ProviderSecurityLog(InternalLog security) {
        super(NullLog.getInstance());
        lines = new CommunitySecurityLog(security);
        this.security = security;
    }

    /** Writes one of Neo4j's own lines. A line that cannot be written never fails what Neo4j was doing. */
    private static void written(Runnable line) {
        try {
            line.run();
        } catch (RuntimeException ignored) {
            // Logging is never a reason to fail the action.
        }
    }

    @Override
    public void warn(String message) {
        written(() -> lines.warn(OperatorText.escape(message)));
    }

    @Override
    public void warn(SecurityContext context, String message) {
        written(() -> security.warn(new OperatorLine(context, message)));
    }

    @Override
    public void info(String message) {
        written(() -> lines.info(OperatorText.escape(message)));
    }

    @Override
    public void info(LoginContext context, String message) {
        written(() -> security.info(new OperatorLine(context, message)));
    }

    @Override
    public void info(SecurityContext context, String message) {
        written(() -> security.info(new OperatorLine(context, message)));
    }

    public void events(ProviderEvents events) {
        this.events = events;
    }

    /** An import the hardened profile refused, by the user and connection of {@code context}. */
    void importRefused(SecurityContext context) {
        var subject = context.subject();
        if (events != null)
            events.denial(
                    new ProviderEvents.ContextInfo(
                            context.connectionInfo(),
                            context.database(),
                            subject.executingUser(),
                            subject.authenticatedUser()),
                    ProviderEvents.Reason.HARDENED_IMPORT);
    }

    /** The end of Neo4j's refusal of a wrong current password ({@code SetOwnPasswordExecutionPlanner}). */
    static final String WRONG_CURRENT_PASSWORD =
            "failed to alter their own password: Invalid principal or credentials.";

    /**
     * Neo4j's refusal of ALTER CURRENT USER to a user who did not log in natively
     * ({@code CheckNativeAuthentication}).
     */
    static final String NOT_NATIVE = "`ALTER CURRENT USER` is not permitted.";

    /**
     * Records {@code refusal} of {@code context}'s ALTER CURRENT USER SET PASSWORD, which Neo4j 5.26 refuses without
     * writing to the security log, when it is a wrong current password (its text ends with Neo4j's wording;
     * reason {@code INVALID_CREDENTIALS}) or the refusal of a user who did not log in natively (reason
     * {@code NOT_NATIVELY_AUTHENTICATED}). Any other refusal is not recorded here. A failure to record is added to
     * {@code refusal} and never thrown, so the client still receives Neo4j's refusal.
     */
    public void ownPasswordRefused(SecurityContext context, Throwable refusal) {
        try {
            ProviderEvents.Reason reason;
            String message = refusal.getMessage();
            if (refusal instanceof org.neo4j.exceptions.InvalidArgumentException
                    && message != null
                    && message.endsWith(WRONG_CURRENT_PASSWORD)) reason = ProviderEvents.Reason.INVALID_CREDENTIALS;
            else if (refusal instanceof org.neo4j.graphdb.security.AuthorizationViolationException violation
                    && !context.nativelyAuthenticated()
                    && NOT_NATIVE.equals(violation.legacyMessage()))
                reason = ProviderEvents.Reason.NOT_NATIVELY_AUTHENTICATED;
            else return;
            if (events == null) return;
            var subject = context.subject();
            events.denial(
                    new ProviderEvents.ContextInfo(
                            context.connectionInfo(),
                            context.database(),
                            subject.executingUser(),
                            subject.authenticatedUser()),
                    reason);
        } catch (RuntimeException failure) {
            refusal.addSuppressed(failure);
        }
    }

    private void denied(ProviderEvents.ContextInfo context) {
        if (events != null) events.denial(context);
    }

    private void denied(SecurityContext context) {
        var subject = context.subject();
        denied(new ProviderEvents.ContextInfo(
                context.connectionInfo(), context.database(), subject.executingUser(), subject.authenticatedUser()));
    }

    private void denied(LoginContext context, String database) {
        var subject = context.subject();
        denied(new ProviderEvents.ContextInfo(
                context.connectionInfo(), database, subject.executingUser(), subject.authenticatedUser()));
    }

    @Override
    public void error(SecurityContext context, String message) {
        denied(context);
    }

    @Override
    public void error(LoginContext context, String message) {
        denied(context, null);
    }

    @Override
    public void error(LoginContext context, String database, String message) {
        denied(context, database);
    }

    @Override
    public void error(ClientConnectionInfo connection, String message) {
        denied(new ProviderEvents.ContextInfo(connection, null, null, null));
    }

    @Override
    public void error(String message) {
        denied((ProviderEvents.ContextInfo) null);
    }
}
