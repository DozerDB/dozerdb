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

import java.lang.reflect.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.neo4j.collection.ResourceRawIterator;
import org.neo4j.graphdb.security.AuthorizationViolationException;
import org.neo4j.internal.kernel.api.exceptions.ProcedureException;
import org.neo4j.internal.kernel.api.procs.ProcedureSignature;
import org.neo4j.internal.kernel.api.security.SecurityContext;
import org.neo4j.kernel.api.QueryLanguage;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.api.procedure.*;
import org.neo4j.logging.internal.LogService;
import org.neo4j.values.AnyValue;
import org.neo4j.values.storable.TextValue;
import org.neo4j.values.storable.Values;
import org.neo4j.values.virtual.ListValue;
import org.neo4j.values.virtual.VirtualValues;

/**
 * Delegates registry construction to the pinned host and watches administrator procedures: each call of a
 * procedure declared {@code @Admin} is written to the security log, and {@code dbms.setConfigValue} is checked
 * before it takes effect. The two procedures that close network connections are not administrator procedures
 * (the host lets a user close its own connections); each connection of another user they close is written to
 * the security log, and a close the host refuses is answered as an ID that names no connection. Every other
 * procedure is called exactly as the host calls it.
 *
 * <p>A connection's call also holds its authorization lease for the duration of each step, so a revoked user's
 * administrator procedure stops. A caller without a lease is in-process code (a plugin's own transaction, an
 * embedded application): it is trusted with full access, as in Neo4j, and is never refused here.
 */
public final class AuditedProcedures implements InvocationHandler {
    /** The message of a row of the host's connection procedures for a connection it closed. */
    private static final String CLOSED = "Connection found";

    /** The user name and message of the host's row for an ID that names no connection. */
    private static final TextValue NO_USER = Values.stringValue("n/a");

    private static final TextValue NOT_FOUND = Values.stringValue("No connection found with this id");

    private GlobalProcedures delegate;

    private AuditedProcedures() {}

    public static GlobalProcedures create() {
        return (GlobalProcedures) Proxy.newProxyInstance(
                GlobalProcedures.class.getClassLoader(),
                new Class<?>[] {GlobalProcedures.class, Consumer.class},
                new AuditedProcedures());
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.getDeclaringClass() == Object.class)
            return switch (method.getName()) {
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> "AuditedProcedures";
            };
        if (method.getName().equals("accept")) {
            delegate = ((Supplier<GlobalProcedures>) args[0]).get();
            return null;
        }
        if (method.getName().equals("getCurrentView")) {
            var view = delegate.getCurrentView();
            return Proxy.newProxyInstance(
                    ProcedureView.class.getClassLoader(),
                    new Class<?>[] {ProcedureView.class},
                    (ignored, called, arguments) -> invokeView(view, called, arguments));
        }
        return invokeTarget(delegate, method, args);
    }

    /** The lease of a client connection, or {@code null} for in-process code, which has none. */
    private static AuthorizationLease lease(SecurityContext context) {
        return context instanceof LeasedSecurityContext leased ? leased.lease() : null;
    }

    /** What a step of an administrator procedure holds while it runs; closing it never fails. */
    private interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    /** Told why a step was turned away before it ran. */
    private interface Refusal {
        void refused(String reason);
    }

    /**
     * The lease's permit for one step. A lease that has ended refuses here, before anything ran; so does a
     * policy change that is still committing, which the caller may retry. Each is logged as a refusal with its
     * own reason.
     */
    private static Permit permit(AuthorizationLease lease, Refusal refusal) {
        if (lease == null) return () -> {};
        try {
            var permit = lease.acquireEffectPermit();
            return permit::close;
        } catch (org.neo4j.graphdb.TransientFailureException pending) {
            refusal.refused("POLICY_CHANGE_PENDING");
            throw pending;
        } catch (RuntimeException ended) {
            refusal.refused("AUTHORIZATION_ENDED");
            throw ended;
        }
    }

    private Object invokeView(ProcedureView view, Method method, Object[] args) throws Throwable {
        if (!method.getName().equals("callProcedure")) return invokeTarget(view, method, args);
        var context = (Context) args[0];
        var signature = signatures(view).get((Integer) args[1]);
        if (signature == null) {
            // In-process code is trusted. A client's call that this index cannot name is never run unclassified.
            if (lease(context.securityContext()) == null) return invokeTarget(view, method, args);
            context.dependencyResolver()
                    .resolveDependency(SecurityEvidenceLog.class)
                    .action(
                            "unknown",
                            "procedure:unknown",
                            SecurityEvidenceLog.REFUSED,
                            "UNCLASSIFIED_PROCEDURE",
                            context.securityContext(),
                            correlation(context));
            throw new IllegalStateException("Unclassified procedure; the call was not run");
        }
        String name = signature.name().toString();
        if (name.equals("dbms.killConnection") || name.equals("dbms.killConnections"))
            return closedConnections(context, refusalsAsNotFound(view, method, args));
        // Only administrator procedures are privileged actions; the host denies them to everyone else.
        if (!signature.admin()
                || !context.securityContext()
                        .allowExecuteAdminProcedure((Integer) args[1])
                        .allowsAccess()) return invokeTarget(view, method, args);
        var security = context.securityContext();
        var log = context.dependencyResolver().resolveDependency(SecurityEvidenceLog.class);
        var correlation = correlation(context);
        boolean configuration = name.equals("dbms.setConfigValue");
        String resource = "procedure:" + name;
        ConfigurationRefusal refusal = null;
        if (configuration) {
            var values = (AnyValue[]) args[2];
            String candidate =
                    values.length > 0 && values[0] instanceof TextValue text ? text.stringValue() : "unknown";
            var config = context.dependencyResolver().resolveDependency(org.neo4j.configuration.Config.class);
            var declared = config.getDeclaredSettings().get(candidate);
            resource = "setting:" + (declared == null ? "unknown" : declared.name());
            // Only owned, pure checks run before the effect. Parsing/listeners remain delegated and uncertain.
            if (declared == null) refusal = ConfigurationRefusal.UNKNOWN;
            else if (config.get(org.neo4j.configuration.DozerDbSettings.security_hardened)
                    && declared.name().startsWith("dbms.ssl.policy.")) refusal = ConfigurationRefusal.HARDENED_TLS;
            else if (config.get(org.neo4j.configuration.DozerDbSettings.security_hardened)
                    && declared.name()
                            .equals(
                                    org.neo4j.configuration.GraphDatabaseSettings.log_queries_early_raw_logging_enabled
                                            .name())) refusal = ConfigurationRefusal.HARDENED_RAW_LOGGING;
            else if (!((org.neo4j.configuration.SettingImpl<?>) declared).dynamic())
                refusal = ConfigurationRefusal.NOT_DYNAMIC;
        }
        if (refusal != null) {
            log.action(name, resource, SecurityEvidenceLog.REFUSED, refusal.name(), security, correlation);
            throw new ProcedureException(
                    org.neo4j.kernel.api.exceptions.Status.Procedure.ProcedureCallFailed,
                    "%s",
                    refusal.diagnostic + "; " + resource);
        }
        var lease = lease(security);
        String target = resource;
        var ended = new Refusal() {
            boolean logged;

            @Override
            public void refused(String reason) {
                if (logged) return;
                logged = true;
                log.action(name, target, SecurityEvidenceLog.REFUSED, reason, security, correlation);
            }
        };
        ResourceRawIterator<AnyValue[], ProcedureException> iterator;
        var entry = permit(lease, ended);
        try (entry) {
            iterator = (ResourceRawIterator<AnyValue[], ProcedureException>) invokeTarget(view, method, args);
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError || failure instanceof ThreadDeath) throw failure;
            log.action(name, target, SecurityEvidenceLog.FAILED, "EFFECTS_POSSIBLE", security, correlation);
            if (configuration) throw configurationFailure(failure, target);
            throw failure;
        }
        if (lease != null) lease.independentEffectCompleted();
        log.action(name, target, SecurityEvidenceLog.COMPLETED, null, security, correlation);
        return new ResourceRawIterator<AnyValue[], ProcedureException>() {
            boolean failed;

            private void failed() {
                // The call was logged as completed when it returned; a later failure of its rows is one more line.
                if (!failed) {
                    failed = true;
                    log.action(name, target, SecurityEvidenceLog.FAILED, "EFFECTS_POSSIBLE", security, correlation);
                }
            }

            @Override
            public boolean hasNext() throws ProcedureException {
                var step = permit(lease, ended);
                try (step) {
                    return iterator.hasNext();
                } catch (ProcedureException | RuntimeException failure) {
                    failed();
                    if (configuration) throw configurationFailure(failure, target);
                    throw failure;
                }
            }

            @Override
            public AnyValue[] next() throws ProcedureException {
                var step = permit(lease, ended);
                try (step) {
                    return iterator.next();
                } catch (ProcedureException | RuntimeException failure) {
                    failed();
                    if (configuration) throw configurationFailure(failure, target);
                    throw failure;
                }
            }

            @Override
            public void close() {
                try {
                    iterator.close();
                } catch (RuntimeException failure) {
                    failed();
                    if (configuration)
                        throw new IllegalStateException(
                                "Configuration change failed; effects may have occurred; inspect " + target);
                    throw failure;
                }
            }
        };
    }

    private record Signatures(long version, Map<Integer, ProcedureSignature> byId) {}

    private volatile Signatures signatures;

    /**
     * Neo4j 5.26's view resolves a procedure by name only, so the signatures of one registry version are indexed by
     * the ID the view calls them with.
     */
    private Map<Integer, ProcedureSignature> signatures(ProcedureView view) throws ProcedureException {
        var current = signatures;
        if (current != null && current.version() == view.signatureVersion()) return current.byId();
        var byId = new HashMap<Integer, ProcedureSignature>();
        for (var language : QueryLanguage.ALL)
            for (var signature : view.getAllProcedures(language).toList())
                byId.put(view.procedure(signature.name(), language).id(), signature);
        signatures = new Signatures(view.signatureVersion(), byId);
        return byId;
    }

    /**
     * The rows of the host's {@code dbms.killConnection} or {@code dbms.killConnections} for the caller's IDs, in
     * the caller's order, with each close the host refuses answered as an ID that names no connection. Neo4j 5.26
     * refuses the close of another user's connection, unless the caller is an administrator, with an error that
     * names the connection's user and ends the call; later Neo4j versions answer with the row of an unknown ID.
     * The host still decides and logs each refusal; only its answer to the caller is replaced.
     */
    private static ResourceRawIterator<AnyValue[], ProcedureException> refusalsAsNotFound(
            ProcedureView view, Method method, Object[] args) {
        var input = (AnyValue[]) args[2];
        // Each call of the host and the one ID it names, or null when it names none.
        var calls = new ArrayList<Object[]>();
        var ids = new ArrayList<AnyValue>();
        if (input.length == 1 && input[0] instanceof ListValue list && list.actualSize() > 1) {
            // A refusal ends the host's call, so each ID of a list is a call of its own, with the same arguments.
            for (var id : list) {
                var one = args.clone();
                one[2] = new AnyValue[] {VirtualValues.list(id)};
                calls.add(one);
                ids.add(id);
            }
        } else {
            calls.add(args);
            ids.add(
                    input.length != 1
                            ? null
                            : input[0] instanceof ListValue list
                                    ? (list.actualSize() == 1 ? list.value(0) : null)
                                    : input[0]);
        }
        return new ResourceRawIterator<AnyValue[], ProcedureException>() {
            private int made;
            private ResourceRawIterator<AnyValue[], ProcedureException> rows;
            private AnyValue[] answer;

            @Override
            public boolean hasNext() throws ProcedureException {
                while (answer == null) {
                    try {
                        if (rows == null) {
                            if (made == calls.size()) return false;
                            rows = call(view, method, calls.get(made++));
                        }
                        if (rows.hasNext()) return true;
                    } catch (ProcedureException | RuntimeException failure) {
                        if (rows == null
                                || !(failure instanceof ProcedureException procedure && refused(procedure))
                                || !(ids.get(made - 1) instanceof TextValue id)) {
                            // Any other failure ends the call, as it ends the host's: no later ID is processed.
                            close();
                            throw failure;
                        }
                        answer = new AnyValue[] {id, NO_USER, NOT_FOUND};
                    }
                    rows.close();
                    rows = null;
                }
                return true;
            }

            @Override
            public AnyValue[] next() throws ProcedureException {
                if (!hasNext()) throw new NoSuchElementException();
                if (answer == null) return rows.next();
                var row = answer;
                answer = null;
                return row;
            }

            @Override
            public void close() {
                answer = null;
                made = calls.size();
                if (rows != null) {
                    var open = rows;
                    rows = null;
                    open.close();
                }
            }
        };
    }

    /** Whether the host refused a close: its authorization error, which names the connection's user. */
    private static boolean refused(ProcedureException failure) {
        return failure.status() == Status.Security.Forbidden
                && failure.getCause() instanceof AuthorizationViolationException;
    }

    private static ResourceRawIterator<AnyValue[], ProcedureException> call(
            ProcedureView view, Method method, Object[] args) throws ProcedureException {
        try {
            return (ResourceRawIterator<AnyValue[], ProcedureException>) invokeTarget(view, method, args);
        } catch (ProcedureException | RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable undeclared) {
            throw new UndeclaredThrowableException(undeclared);
        }
    }

    /**
     * The rows of a procedure that closes connections, unchanged. The host closes a connection when it produces
     * the connection's row, which its iterator does in {@code hasNext()}; this iterator takes that row there too
     * and writes it to the security log before answering, so every connection the host closed has its line,
     * however many rows the caller then reads.
     */
    private static ResourceRawIterator<AnyValue[], ProcedureException> closedConnections(
            Context context, ResourceRawIterator<AnyValue[], ProcedureException> rows) {
        return new ResourceRawIterator<AnyValue[], ProcedureException>() {
            private AnyValue[] pending;

            @Override
            public boolean hasNext() throws ProcedureException {
                if (pending == null && rows.hasNext()) {
                    pending = rows.next();
                    closed(context, pending);
                }
                return pending != null;
            }

            @Override
            public AnyValue[] next() throws ProcedureException {
                if (!hasNext()) throw new NoSuchElementException();
                var row = pending;
                pending = null;
                return row;
            }

            @Override
            public void close() {
                pending = null;
                rows.close();
            }
        };
    }

    /**
     * Writes the closed connection of a row, unless the row closed nothing or the connection was the caller's
     * own (the host's rule: the caller has the connection's user name). A connection without a user name is
     * written as {@code user:unknown}. Never fails the call.
     */
    private static void closed(Context context, AnyValue[] row) {
        try {
            if (row.length != 3
                    || !(row[0] instanceof TextValue id)
                    || !(row[1] instanceof TextValue || row[1] == Values.NO_VALUE)
                    || !(row[2] instanceof TextValue message)) return;
            var security = context.securityContext();
            if (!message.stringValue().equals(CLOSED)) return;
            // A Bolt connection before LOGON or after LOGOFF has no user name, so it is never the caller's own.
            String user = row[1] instanceof TextValue text ? text.stringValue() : "";
            if (!user.isEmpty() && security.subject().hasUsername(user)) return;
            String name = user.isEmpty() ? "unknown" : user;
            context.dependencyResolver()
                    .resolveDependency(SecurityEvidenceLog.class)
                    .action(
                            "TERMINATE_CONNECTION",
                            "connection:" + id.stringValue() + ",user:" + name,
                            SecurityEvidenceLog.COMPLETED,
                            null,
                            security,
                            correlation(context));
        } catch (RuntimeException | Error unwritten) {
            if (unwritten instanceof VirtualMachineError) throw unwritten;
            try {
                // Type only: the failure can carry names a client chose.
                context.dependencyResolver()
                        .resolveDependency(LogService.class)
                        .getInternalLog(AuditedProcedures.class)
                        .warn("A security log line could not be written: "
                                + unwritten.getClass().getName());
            } catch (RuntimeException ignored) {
                // Logging is never a reason to fail the call.
            }
        }
    }

    private static SecurityEvidenceLog.Correlation correlation(Context context) {
        try {
            var transaction = context.internalTransactionOrNull();
            return transaction == null
                    ? null
                    : SecurityEvidenceLog.Correlation.capture(
                            transaction.kernelTransaction(),
                            context.securityContext().database());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private enum ConfigurationRefusal {
        UNKNOWN("Unknown setting; no such setting is declared"),
        HARDENED_TLS(
                "dbms.security.hardened requires TLS policy changes in neo4j.conf followed by a restart; runtime change or reset refused"),
        HARDENED_RAW_LOGGING(
                "dbms.security.hardened refuses early raw query logging, which writes query text with its passwords "
                        + "before parsing; runtime change or reset refused"),
        NOT_DYNAMIC("Setting is not dynamic and can not be changed at runtime");

        final String diagnostic;

        ConfigurationRefusal(String diagnostic) {
            this.diagnostic = diagnostic;
        }
    }

    private static ProcedureException configurationFailure(Throwable failure, String resource) {
        var status = failure instanceof org.neo4j.kernel.api.exceptions.Status.HasStatus typed
                ? typed.status()
                : org.neo4j.kernel.api.exceptions.Status.Procedure.ProcedureCallFailed;
        // Never chain the original: parser/listener messages, GQL causes and suppressed failures can contain values.
        return new ProcedureException(
                status, "%s", "Configuration change failed; effects may have occurred; inspect " + resource);
    }

    private static Object invokeTarget(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
