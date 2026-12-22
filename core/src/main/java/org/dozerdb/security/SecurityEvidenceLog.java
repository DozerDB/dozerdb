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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.neo4j.internal.kernel.api.security.AbstractSecurityLog.ContextInfo;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.logging.InternalLog;
import org.neo4j.logging.NullLog;
import org.neo4j.logging.log4j.Neo4jMapMessage;

/**
 * Writes security events to the security log, as Neo4j does: once, when the event happens, through the
 * configured logger. Nothing is stored or replayed, and a line that cannot be written never refuses or fails the
 * action it describes.
 */
public final class SecurityEvidenceLog {
    public static final SecurityEvidenceLog NONE =
            new SecurityEvidenceLog(NullLog.getInstance(), NullLog.getInstance());

    /** Outcomes of a privileged action. */
    public static final String COMPLETED = "COMPLETED";

    public static final String COMMITTED = "COMMITTED";
    public static final String FAILED = "FAILED";
    public static final String REFUSED = "REFUSED";

    /** The longest field value the security log writes whole; a longer one is cut and marked {@code [truncated]}. */
    public static final int FIELD_LIMIT = 1024;

    private final InternalLog security;
    private final InternalLog diagnostics;
    private final String distribution = PolicyAuditEvent.distributionVersion();
    private volatile String serverId = "unknown";

    /**
     * @param security the security logger
     * @param diagnostics where a line that could not be written is noted, by exception type only
     */
    public SecurityEvidenceLog(InternalLog security, InternalLog diagnostics) {
        this.security = security;
        this.diagnostics = diagnostics;
    }

    public void serverId(String serverId) {
        this.serverId = serverId;
    }

    /** A transaction that names its executing query itself, also when its authorization has ended. */
    public interface QuerySource {
        /** {@code query-<id>}, or {@code unknown} between statements. */
        String executingQueryId();
    }

    /** Where an action ran, for correlation with the query log. */
    public record Correlation(String transactionId, String queryId) {
        public static final Correlation UNKNOWN = new Correlation("unknown", "unknown");

        public static Correlation capture(KernelTransaction transaction, String database) {
            String queryId = "unknown";
            String id = database + "-transaction-" + transaction.getTransactionSequenceNumber();
            // The pinned worker wrapper exposes the original transaction number but forbids statement acquisition.
            if (transaction instanceof org.neo4j.kernel.impl.api.parallel.ExecutionContextProcedureKernelTransaction)
                return new Correlation(id, queryId);
            if (transaction instanceof QuerySource source) {
                try {
                    queryId = source.executingQueryId();
                } catch (RuntimeException unavailable) {
                    // The transaction number is still known.
                }
                return new Correlation(id, queryId);
            }
            try (var statement = transaction.acquireStatement()) {
                if (statement instanceof org.neo4j.kernel.impl.api.KernelStatement current)
                    queryId = current.queryRegistry()
                            .executingQuery()
                            .map(query -> "query-" + query.id())
                            .orElse("unknown");
            } catch (RuntimeException unavailable) {
                // A transaction that is closing has no statement; the transaction number is still known.
            }
            return new Correlation(id, queryId);
        }
    }

    /**
     * An administration command on the system database, in Neo4j's own form: the user and the command text the
     * planner prepared for the security log, in which password literals are already replaced.
     * {@link OperatorText} escapes what would change how the line reads.
     */
    public void command(SecurityContext context, String command) {
        try {
            security.info(new OperatorLine(ContextInfo.from(context), command));
        } catch (RuntimeException | Error failure) {
            unwritten(failure);
        }
    }

    /** A committed policy change, as {@link PolicyAuditEvent} described it. */
    public void policy(Map<String, Object> event) {
        try {
            if (security.isInfoEnabled()) security.info(new PolicyAuditMessage(event));
        } catch (RuntimeException | Error failure) {
            unwritten(failure);
        }
    }

    /** A policy state an operator still has to act on, as {@link PolicyAuditEvent} described it. */
    public void pending(Map<String, Object> event) {
        try {
            if (security.isWarnEnabled()) security.warn(new PolicyAuditMessage(event));
        } catch (RuntimeException | Error failure) {
            unwritten(failure);
        }
    }

    /**
     * A privileged action or a refusal.
     *
     * @param action what was attempted, such as a procedure name or {@code SCHEMA_CHANGE}
     * @param resource what it concerned; never an argument value, a setting value or query text
     * @param outcome one of the outcome constants of this class
     * @param reason why, for a refusal or failure; {@code null} otherwise
     */
    public void action(
            String action,
            String resource,
            String outcome,
            String reason,
            SecurityContext context,
            Correlation correlation) {
        written(
                outcome,
                () -> event(
                        action,
                        resource,
                        outcome,
                        reason == null ? "PRIVILEGED_ACTION" : reason,
                        actor(context),
                        correlation == null ? Correlation.UNKNOWN : correlation));
    }

    /**
     * Something the server did on its own, as {@link #server(String, String, String, String, String)}, that an
     * operator should check: written at WARN whatever the outcome, with the file-system path it concerned in the
     * entry's {@code target} field and in its message.
     *
     * @param target the path it concerned, such as where a link pointed; never a setting value or query text
     */
    public void server(String origin, String action, String resource, String outcome, String reason, String target) {
        // Handed to the writer as a warning, whatever the entry's own outcome: it writes at WARN, behind the same
        // level check as every other warning.
        written(WARNING, () -> {
            var event = event(
                    action,
                    resource,
                    outcome,
                    reason,
                    new Actor(origin, origin, origin, "unknown", -1L, "server", "unknown", "system"),
                    Correlation.UNKNOWN);
            event.put("target", bounded(target));
            return event;
        });
    }

    /** Not an outcome: makes {@link #written} write an entry at WARN. */
    private static final String WARNING = "WARNING";

    /**
     * Something the server did or refused on its own, with no user: completing work a committed command left
     * behind. The entry has the form of {@link #action}; {@code origin} stands where the users would, as the
     * origins of policy changes without an authenticated user do.
     *
     * @param origin where the action came from, such as {@code local-recovery}; never a user name
     * @param resource what it concerned; never a setting value or query text
     * @param outcome one of the outcome constants of this class
     * @param reason why
     */
    public void server(String origin, String action, String resource, String outcome, String reason) {
        written(
                outcome,
                () -> event(
                        action,
                        resource,
                        outcome,
                        reason,
                        new Actor(origin, origin, origin, "unknown", -1L, "server", "unknown", "system"),
                        Correlation.UNKNOWN));
    }

    /** Writes one entry of {@link #action} or {@link #server}: an ordinary outcome at INFO, any other at WARN. */
    private void written(String outcome, java.util.function.Supplier<Map<String, Object>> event) {
        try {
            boolean ordinary = outcome.equals(COMPLETED) || outcome.equals(COMMITTED);
            if (ordinary ? !security.isInfoEnabled() : !security.isWarnEnabled()) return;
            var message = new ActionMessage(event.get());
            if (ordinary) security.info(message);
            else security.warn(message);
        } catch (RuntimeException | Error failure) {
            unwritten(failure);
        }
    }

    private void unwritten(Throwable failure) {
        if (failure instanceof VirtualMachineError fatal) throw fatal;
        try {
            // Type only: a logging failure can carry the line, and with it names a client chose.
            diagnostics.warn("A security log line could not be written: "
                    + failure.getClass().getName());
        } catch (RuntimeException ignored) {
            // Logging is never a reason to fail the action.
        }
    }

    /** Who acted, and from where: the fields in which a user's action and the server's own differ. */
    private record Actor(
            String authenticatedUser,
            String executingUser,
            String provider,
            String principalId,
            long policyRevision,
            String source,
            String connectionId,
            String database) {}

    private static Actor actor(SecurityContext context) {
        String provider = "unknown";
        String principal = "unknown";
        long revision = -1;
        if (context instanceof NativeSecurityProvider.Context nativeContext) {
            provider = "native";
            principal = nativeContext.principalId();
            revision = nativeContext.policyRevision();
        } else if (context instanceof CredentialProvenance credential
                && context instanceof PolicyProvenance provenance
                && credential.authenticatedIdentity() != null) {
            // The verified provider-qualified identity; a colliding display name is never consulted.
            provider = bounded(credential.authenticatedIdentity().provider());
            principal = bounded(credential.authenticatedIdentity().principalId());
            revision = provenance.policyRevision();
        }
        return new Actor(
                bounded(context.subject().authenticatedUser()),
                bounded(context.subject().executingUser()),
                provider,
                principal,
                revision,
                // Never the connection's client-supplied user agent or request URI.
                PolicyAuditEvent.safe(context.connectionInfo().protocol()) + " "
                        + PolicyAuditEvent.safe(context.connectionInfo().clientAddress()),
                bounded(context.connectionInfo().connectionId()),
                bounded(context.database()));
    }

    /** The one field set of every {@link #action} and {@link #server} entry, in order. */
    private Map<String, Object> event(
            String action, String resource, String outcome, String reason, Actor actor, Correlation correlation) {
        var event = new LinkedHashMap<String, Object>();
        event.put("schemaVersion", PolicyAuditEvent.SCHEMA_VERSION);
        event.put("eventId", UUID.randomUUID().toString());
        event.put("eventTime", Instant.now().toString());
        event.put("outcome", outcome);
        event.put("action", bounded(action));
        // Long enough for a group of transaction identifiers or a schema change's names; a longer one is marked.
        event.put("resource", PolicyAuditEvent.safe(resource));
        event.put("reason", reason);
        event.put("authenticatedUser", actor.authenticatedUser());
        event.put("executingUser", actor.executingUser());
        event.put("provider", actor.provider());
        event.put("principalId", actor.principalId());
        event.put("authenticatedPrincipalId", actor.principalId());
        event.put("policyRevision", actor.policyRevision());
        event.put("source", actor.source());
        event.put("connectionId", actor.connectionId());
        event.put("database", actor.database());
        event.put("transactionId", correlation.transactionId());
        event.put("queryId", correlation.queryId());
        event.put("serverId", serverId);
        event.put("distributionVersion", distribution);
        return event;
    }

    private static String bounded(String value) {
        if (value == null || value.isBlank()) return "unknown";
        return value.length() <= 256
                ? PolicyAuditEvent.safe(value)
                : PolicyAuditEvent.safe(value.substring(0, 256)) + "[truncated]";
    }

    private static final class ActionMessage extends Neo4jMapMessage {
        private final String text;

        ActionMessage(Map<String, Object> event) {
            super(8);
            String actor = (String) event.get("executingUser");
            String authenticated = (String) event.get("authenticatedUser");
            String message = "action=" + event.get("action") + " resource=" + event.get("resource") + " outcome="
                    + event.get("outcome") + " reason=" + event.get("reason")
                    + (event.containsKey("target") ? " target=" + event.get("target") : "") + " eventId="
                    + event.get("eventId");
            text = "[" + authenticated + ":" + actor + "]: " + message;
            with("type", "security");
            with("source", (String) event.get("source"));
            with("database", (String) event.get("database"));
            with("authenticatedUser", authenticated);
            with("executingUser", actor);
            with("message", message);
            with("dozerdb", event);
        }

        @Override
        protected void formatAsString(StringBuilder builder) {
            builder.append(text);
        }
    }
}
