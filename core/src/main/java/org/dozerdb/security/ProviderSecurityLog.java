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

import java.util.Map;
import org.neo4j.gqlstatus.GqlStatus;
import org.neo4j.gqlstatus.GqlStatusInfoCodes;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.security.AuthenticationResult;
import org.neo4j.internal.kernel.api.security.CommunitySecurityLog;
import org.neo4j.internal.kernel.api.security.LoginContext;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.exception.InvalidAuthTokenException;
import org.neo4j.logging.InternalLog;
import org.neo4j.logging.NullLog;

/**
 * The security log Neo4j's own code writes to.
 *
 * <p>An {@code error} is a denial: it becomes a bounded event, and its diagnostic text never enters evidence.
 * A {@code warn} or an {@code info} is one of Neo4j's own lines (a plugin procedure in a deprecated namespace, the
 * initial user created at first start, its password already masked) and goes to the security logger as Neo4j
 * wrote it, at its own level, except that {@link OperatorText} escapes what would change how the line reads. A
 * {@code debug} is discarded at every level: Neo4j's debug lines repeat each user name a client asks for, which is
 * input an unauthenticated client chooses.
 *
 * <p>One context-free {@code error} is not a denial: the one Bolt writes for a login it refuses (Neo4j's
 * {@code BasicAuthentication}). The provider that refused the login has already recorded it with its reason, so that
 * call writes nothing. {@link #boltLogins} marks the refused login with the text and status Bolt will report; only
 * the next context-free {@code error} on that thread with exactly that text and status is dropped. Any other
 * context-free {@code error} is recorded, and clears the mark, so a mark Bolt never used cannot hide a denial.
 *
 * <p>Neo4j also reports a refused {@code ALTER CURRENT USER SET PASSWORD} without a context. While DozerDB runs that
 * command ({@link #ownPasswordChange}), such a report is recorded as the changing user's denial, with reason
 * {@code INVALID_CREDENTIALS} when its text ends with Neo4j's wording of a wrong current password. A user who did not
 * log in natively is refused that command without any report; DozerDB records it, with reason
 * {@code NOT_NATIVELY_AUTHENTICATED}.
 */
public final class ProviderSecurityLog extends CommunitySecurityLog {
    private final CommunitySecurityLog lines;
    private final InternalLog security;
    private ProviderEvents events;
    /** The status of every report Bolt writes of a refused login ({@code SecurityExceptionLogger}). */
    private static final GqlStatus BOLT_REPORT = GqlStatusInfoCodes.STATUS_42NFF.getGqlStatus();
    /** Bolt's report texts for a refused login result: a rate-limited one, and any other. */
    private static final String RATE_LIMITED =
            org.neo4j.bolt.security.error.AuthenticationException.rateLimit().legacyMessage();

    private static final String UNAUTHORIZED =
            org.neo4j.bolt.security.error.AuthenticationException.unauthorized().legacyMessage();
    /** The text Bolt will report for the login it refused on this thread, until the next context-free error. */
    private final ThreadLocal<String> refusedBoltLogin = new ThreadLocal<>();
    /** The user whose ALTER CURRENT USER SET PASSWORD runs on this thread. */
    private final ThreadLocal<org.neo4j.internal.kernel.api.security.SecurityContext> ownPasswordChange =
            new ThreadLocal<>();

    /** The end of Neo4j's refusal of a wrong current password ({@code SetOwnPasswordExecutionPlanner}). */
    static final String WRONG_CURRENT_PASSWORD =
            "failed to alter their own password: Invalid principal or credentials.";

    /** @param security the security logger, for Neo4j's own {@code warn} and {@code info} lines */
    public ProviderSecurityLog(InternalLog security) {
        super(NullLog.getInstance());
        lines = new CommunitySecurityLog(security);
        this.security = security;
    }

    private static String formatted(String format, Object[] args) {
        return args == null || args.length == 0 ? format : String.format(format, args);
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
    public void warn(String format, Object... args) {
        written(() -> lines.warn(format, OperatorText.escape(args)));
    }

    @Override
    public void warn(ContextInfo context, String message) {
        written(() -> security.warn(new OperatorLine(context, message)));
    }

    @Override
    public void warn(ContextInfo context, String format, Object... args) {
        written(() -> security.warn(new OperatorLine(context, formatted(format, args))));
    }

    @Override
    public void info(String message) {
        written(() -> lines.info(OperatorText.escape(message)));
    }

    @Override
    public void info(String format, Object... args) {
        written(() -> lines.info(format, OperatorText.escape(args)));
    }

    @Override
    public void info(ContextInfo context, String message) {
        written(() -> security.info(new OperatorLine(context, message)));
    }

    @Override
    public void info(ContextInfo context, String format, Object... args) {
        written(() -> security.info(new OperatorLine(context, formatted(format, args))));
    }

    @Override
    public boolean isWarnEnabled() {
        return lines.isWarnEnabled();
    }

    @Override
    public boolean isInfoEnabled() {
        return lines.isInfoEnabled();
    }

    public void events(ProviderEvents events) {
        this.events = events;
    }

    /** An import the hardened profile refused, by the user and connection of {@code context}. */
    void importRefused(org.neo4j.internal.kernel.api.security.SecurityContext context) {
        if (events != null) events.denial(ContextInfo.from(context), ProviderEvents.Reason.HARDENED_IMPORT);
    }

    /**
     * The logins Bolt makes through {@code logins}. Bolt reports a login refused by its result or by an invalid
     * token on the same thread, straight away, as one context-free {@code error}; that one call is not recorded again.
     */
    public AuthManager boltLogins(AuthManager logins) {
        return new AuthManager() {
            @Override
            public LoginContext login(Map<String, Object> token, ClientConnectionInfo connection)
                    throws InvalidAuthTokenException {
                refusedBoltLogin.remove();
                try {
                    var login = logins.login(token, connection);
                    var result = login.subject().getAuthenticationResult();
                    if (result == AuthenticationResult.TOO_MANY_ATTEMPTS) refusedBoltLogin.set(RATE_LIMITED);
                    else if (result != AuthenticationResult.SUCCESS
                            && result != AuthenticationResult.PASSWORD_CHANGE_REQUIRED)
                        refusedBoltLogin.set(UNAUTHORIZED);
                    return login;
                } catch (InvalidAuthTokenException invalid) {
                    // Bolt reports it with the exception's own text.
                    if (invalid.legacyMessage() != null) refusedBoltLogin.set(invalid.legacyMessage());
                    throw invalid;
                }
            }

            @Override
            public LoginContext impersonate(LoginContext original, String user) {
                return logins.impersonate(original, user);
            }
        };
    }

    /**
     * Neo4j's refusal of ALTER CURRENT USER to a user who did not log in natively
     * ({@code CheckNativeAuthentication}).
     */
    private static final String NOT_NATIVE =
            org.neo4j.graphdb.security.AuthorizationViolationException.alterCurrentUserNotAllowed()
                    .legacyMessage();

    /**
     * Runs {@code change}, the ALTER CURRENT USER SET PASSWORD of {@code context}'s user: a refusal Neo4j reports
     * without a context meanwhile is recorded once, as that user's, and so is the refusal of a user who did not log
     * in natively, which Neo4j does not report. Recording never replaces the refusal.
     */
    public <T> T ownPasswordChange(
            org.neo4j.internal.kernel.api.security.SecurityContext context, java.util.function.Supplier<T> change) {
        var outer = ownPasswordChange.get();
        ownPasswordChange.set(context);
        try {
            return change.get();
        } catch (org.neo4j.graphdb.security.AuthorizationViolationException refusal) {
            try {
                if (events != null && !context.nativelyAuthenticated() && NOT_NATIVE.equals(refusal.legacyMessage()))
                    events.denial(ContextInfo.from(context), ProviderEvents.Reason.NOT_NATIVELY_AUTHENTICATED);
            } catch (RuntimeException failure) {
                refusal.addSuppressed(failure);
            }
            throw refusal;
        } finally {
            if (outer == null) ownPasswordChange.remove();
            else ownPasswordChange.set(outer);
        }
    }

    /** Records a refused change of {@code context}'s own password that Neo4j reported as {@code message}. */
    void ownPasswordRefused(org.neo4j.internal.kernel.api.security.SecurityContext context, String message) {
        if (events != null)
            written(() -> events.denial(
                    ContextInfo.from(context),
                    message != null && message.endsWith(WRONG_CURRENT_PASSWORD)
                            ? ProviderEvents.Reason.INVALID_CREDENTIALS
                            : ProviderEvents.Reason.ACCESS_DENIED));
    }

    private void denied(ContextInfo context) {
        if (events != null) events.denial(context);
    }

    @Override
    public void error(ContextInfo context, String message, GqlStatus status) {
        denied(context);
    }

    @Override
    public void error(ContextInfo context, String message) {
        denied(context);
    }

    @Override
    public void error(ContextInfo context, String format, Object... args) {
        denied(context);
    }

    @Override
    public void error(String message, GqlStatus status) {
        String reported = refusedBoltLogin.get();
        refusedBoltLogin.remove();
        // Bolt's report of the login it just refused, which the provider has recorded.
        if (reported != null && reported.equals(message) && BOLT_REPORT.equals(status)) return;
        var changing = ownPasswordChange.get();
        if (changing != null) ownPasswordRefused(changing, message);
        else denied(null);
    }

    @Override
    public void error(String message) {
        refusedBoltLogin.remove();
        denied(null);
    }

    @Override
    public void error(String format, Object... args) {
        refusedBoltLogin.remove();
        denied(null);
    }
}
