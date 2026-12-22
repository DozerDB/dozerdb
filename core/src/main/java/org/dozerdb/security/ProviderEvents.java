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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.logging.InternalLog;

/**
 * Authentication and denial events, delivered to the security log through a bounded queue.
 *
 * <p>No event is left out for want of room: when the queue is full, or the server is stopping, the thread that
 * raised the event writes it itself, as Neo4j writes every security-log line. Nothing waits for room, so nothing
 * is refused or held back by the queue; a thread that writes its own line takes as long as the sink does. An
 * event is dropped, and counted, only when it cannot be written: the sink rejects a caller's line, the event
 * cannot be built, or a stop gives up on a sink that still holds the delivery thread.
 */
public final class ProviderEvents extends org.neo4j.kernel.lifecycle.LifecycleAdapter {
    public enum Action {
        AUTHENTICATION_SUCCESS,
        AUTHENTICATION_FAILURE,
        AUTHORIZATION_DENIED,
        TRUST_FAILURE
    }

    public enum Reason {
        AUTHENTICATED,
        PASSWORD_CHANGE_REQUIRED,
        INVALID_CREDENTIALS,
        INVALID_TOKEN,
        IDENTITY_CHANGED,
        ACCESS_DENIED,
        PROVIDER_UNAVAILABLE,
        /** An otherwise valid external credential whose expiry has passed. */
        TOKEN_EXPIRED,
        /** No key of the configured provider carries the credential's key ID. */
        UNKNOWN_KEY,
        /** The provider no longer publishes the key that signed an admitted credential. */
        KEY_WITHDRAWN,
        /** A client tried to authenticate on the routing connector, which accepts no client authentication. */
        ROUTING_CONNECTOR,
        /** The hardened profile refused an import: a blocked address, a redirect, or a file outside the directory. */
        HARDENED_IMPORT,
        /**
         * A user who did not log in natively was refused a change of their own password, which only native users
         * make.
         */
        NOT_NATIVELY_AUTHENTICATED
    }

    /** Where events are written. The delivery thread and the threads that raise events may call it at once. */
    @FunctionalInterface
    public interface Sink {
        void append(Map<String, Object> event) throws Exception;

        /** Whether this sink writes events of {@code action} at all; one it does not write is never handed to it. */
        default boolean writes(Action action) {
            return true;
        }
    }

    @FunctionalInterface
    public interface HealthSource {
        Health snapshot();
    }
    /** Immutable provider identity facts; external providers do not depend on the native policy implementation. */
    public record Principal(
            String authenticatedId, String executingId, long policyRevision, java.util.Set<String> effectiveRoles) {
        public Principal {
            effectiveRoles = effectiveRoles == null ? null : java.util.Set.copyOf(effectiveRoles);
        }

        public Principal(String authenticatedId, String executingId, long policyRevision) {
            this(authenticatedId, executingId, policyRevision, null);
        }
    }

    /** The selected facts of a kernel callback; Neo4j 5.26 passes the whole security context instead. */
    public record ContextInfo(
            ClientConnectionInfo connectionInfo, String database, String executingUser, String authenticatedUser) {}

    private final Sink sink;
    private final java.util.concurrent.ArrayBlockingQueue<Map<String, Object>> queue;
    private final java.util.concurrent.atomic.AtomicLong sequence = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong appended = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong synchronous = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong failures = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong suppressed = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong firstGap = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastGap = new java.util.concurrent.atomic.AtomicLong();
    private final String processId = UUID.randomUUID().toString();
    private final String distribution = PolicyAuditEvent.distributionVersion();
    private final int capacity;
    private volatile Map<String, Object> current;
    private volatile boolean unavailable;
    private volatile boolean callerRejected;
    private volatile boolean stopped;
    private long retryAt;
    private long attempt;
    private java.util.concurrent.ScheduledExecutorService executor;
    private final String serverId;
    private final boolean logSuccess;

    public ProviderEvents(Sink sink, String serverId, boolean logSuccess, int capacity) {
        this.sink = sink;
        this.capacity = capacity;
        this.queue = new java.util.concurrent.ArrayBlockingQueue<>(capacity);
        this.serverId = serverId;
        this.logSuccess = logSuccess;
    }

    public void authentication(
            Action action,
            Reason reason,
            String attempted,
            NativePolicy.Identity identity,
            ClientConnectionInfo connection) {
        String name = identity == null ? null : identity.name();
        record(action, reason, "native", attempted, new ContextInfo(connection, null, name, name), principal(identity));
    }

    public void denial(ContextInfo context) {
        denial(context, Reason.ACCESS_DENIED);
    }

    public void denial(ContextInfo context, Reason reason) {
        if (context != null && context.connectionInfo() instanceof ProviderConnectionInfo connection) {
            var identity = connection.authenticatedIdentity();
            record(
                    Action.AUTHORIZATION_DENIED,
                    reason,
                    identity.provider(),
                    null,
                    context,
                    new Principal(
                            identity.principalId(),
                            identity.principalId(),
                            connection.policyRevision(),
                            connection.effectiveRoles()));
            return;
        }
        // ContextInfo has names, not the immutable principal. Never look up a possibly replaced user to invent it.
        record(Action.AUTHORIZATION_DENIED, reason, "native", null, context, null);
    }

    /** Provider adapter contract accepts only selected facts, never authentication maps or exception messages. */
    public void record(
            Action action, Reason reason, String provider, String attempted, ContextInfo context, Principal identity) {
        if (action == Action.AUTHENTICATION_SUCCESS && !logSuccess || !written(action)) {
            suppressed.incrementAndGet();
            return;
        }
        long number = sequence.incrementAndGet();
        Map<String, Object> queued;
        try {
            var event = new LinkedHashMap<String, Object>();
            event.put("schemaVersion", 1L);
            event.put("id", UUID.randomUUID().toString());
            event.put("eventTime", Instant.now().toString());
            event.put("serverId", serverId);
            event.put("distributionVersion", distribution);
            event.put("action", action.name());
            event.put("outcome", action == Action.AUTHENTICATION_SUCCESS ? "SUCCESS" : "DENIED");
            event.put("reason", reason.name());
            event.put("provider", safe(provider));
            event.put("attemptedUser", safe(attempted));
            event.put("authenticatedUser", safe(context == null ? null : context.authenticatedUser()));
            event.put("executingUser", safe(context == null ? null : context.executingUser()));
            event.put("principalId", identity == null ? "unknown" : safe(identity.executingId()));
            event.put("authenticatedPrincipalId", identity == null ? "unknown" : safe(identity.authenticatedId()));
            event.put("revision", identity == null ? -1L : identity.policyRevision());
            var roles = identity == null ? null : identity.effectiveRoles();
            event.put(
                    "effectiveRoles",
                    roles == null
                            ? List.of()
                            : roles.stream()
                                    .sorted()
                                    .limit(128)
                                    .map(ProviderEvents::safe)
                                    .toList());
            event.put("effectiveRoleCount", roles == null ? -1 : roles.size());
            event.put("effectiveRolesComplete", roles != null && roles.size() <= 128);
            event.put("database", safe(context == null ? null : context.database()));
            var connection = context == null ? null : context.connectionInfo();
            event.put(
                    "source",
                    connection == null
                            ? "unknown"
                            : safe(connection.protocol()) + ":" + safe(connection.clientAddress()));
            event.put("connectionId", connection == null ? "unknown" : safe(connection.connectionId()));
            event.put("sessionId", "unknown");
            event.put("queryId", "unknown");
            event.put("transactionId", "unknown");
            event.put("resources", List.of(event.get("database")));
            event.put("targets", List.of());
            event.put("processId", processId);
            event.put("sequence", number);
            queued = java.util.Collections.unmodifiableMap(event);
        } catch (Exception ignored) {
            gap(number);
            return;
        }
        // An event offered while the server stops may miss the last delivery; whoever takes it out writes it.
        if (!stopped && queue.offer(queued) && !(stopped && queue.remove(queued))) return;
        appendOnCaller(queued, number);
    }

    /** Whether the sink writes events of this action at all; an operator's log level can leave them out. */
    private boolean written(Action action) {
        try {
            return sink.writes(action);
        } catch (RuntimeException unknown) {
            return true;
        }
    }

    /**
     * Writes an event that the queue could not take, on the thread that raised it. It is tried once: a line the
     * sink rejects is counted as a failed delivery and as dropped, and the caller carries on.
     */
    private void appendOnCaller(Map<String, Object> event, long number) {
        try {
            sink.append(output(event, 1));
            appended.incrementAndGet();
            synchronous.incrementAndGet();
        } catch (Throwable failure) {
            callerRejected = true;
            gap(number);
            rejected(failure);
        }
    }

    /**
     * Counts an append the sink rejected. The thread carries on, with its interrupt restored; only an error no
     * thread may swallow is thrown again.
     */
    private void rejected(Throwable failure) {
        failures.incrementAndGet();
        if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        if (failure instanceof VirtualMachineError fatal) throw fatal;
        if (failure instanceof ThreadDeath fatal) throw fatal;
    }

    /** The event as it is written: with this attempt's number and the gaps known when it is written. */
    private Map<String, Object> output(Map<String, Object> event, long deliveryAttempt) {
        var output = new LinkedHashMap<>(event);
        output.put("deliveryAttempt", deliveryAttempt);
        output.put("droppedBeforeAppend", dropped.get());
        output.put("firstGapSequence", firstGap.get());
        output.put("lastGapSequence", lastGap.get());
        return java.util.Collections.unmodifiableMap(output);
    }

    public static Principal principal(NativePolicy.Identity identity) {
        return identity == null
                ? null
                : new Principal(identity.principalId(), identity.principalId(), identity.revision());
    }

    /**
     * The security logger as a sink. A successful login is written at INFO; a failure or a denial at ERROR, the
     * level at which Neo4j writes a denial ({@code AbstractSecurityLog.error}), so a logger set to WARN or ERROR
     * still gets them.
     */
    public static Sink securityLog(InternalLog log) {
        return new Sink() {
            @Override
            public boolean writes(Action action) {
                return action == Action.AUTHENTICATION_SUCCESS
                        ? SafeDiagnosticLogs.infoEnabled(log)
                        : SafeDiagnosticLogs.errorEnabled(log);
            }

            @Override
            public void append(Map<String, Object> event) {
                var message = new ProviderEventMessage(event);
                if (Action.AUTHENTICATION_SUCCESS.name().equals(event.get("action"))) log.info(message);
                else log.error(message);
            }
        };
    }

    private void gap(long number) {
        dropped.incrementAndGet();
        firstGap.accumulateAndGet(number, (old, next) -> old == 0 ? next : Math.min(old, next));
        lastGap.accumulateAndGet(number, Math::max);
    }

    @Override
    public void start() {
        executor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "dozer-provider-event-delivery");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::deliver, 20, 20, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void deliver() {
        if (stopped || System.nanoTime() < retryAt) return;
        for (int i = 0; i < 32 && !stopped; i++) {
            if (current == null) current = queue.poll();
            if (current == null) return;
            try {
                sink.append(output(current, ++attempt));
                appended.incrementAndGet();
                current = null;
                unavailable = false;
                attempt = 0;
            } catch (Throwable failure) {
                unavailable = true;
                retryAt = System.nanoTime()
                        + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                                Math.min(5000, 250L << Math.min(4, attempt)));
                rejected(failure);
                return;
            }
        }
    }

    public Health health() {
        return new Health(this);
    }

    /**
     * Counters describe memory admission and logger appends, never local or remote durability.
     *
     * <p>{@code observed} counts every event given a sequence number. Each ends in {@code appended} (the sink took
     * it, from the queue or from the thread that raised it; {@code synchronous} counts the latter part) or in
     * {@code dropped} (it was not written), so {@code observed = appended + dropped + queued + inFlight}. A full
     * queue drops nothing; an event is dropped when the sink rejects it from the thread that raised it or from the
     * stop-time flush, when it could not be built, or when a stop left it in the queue behind a held delivery
     * thread. {@code deliveryFailures} counts rejected appends: the delivery thread retries its event, any other
     * thread does not, and that line is then dropped. {@code suppressed} events are those the configuration leaves
     * out; they get no sequence number. The reason names the first of: {@code STOPPED},
     * {@code DELIVERY_UNAVAILABLE} (the delivery thread's last append was rejected), {@code LOG_REJECTED_LINE} (a
     * line written by the thread that raised it was rejected), {@code CAPTURE_FAILED} (an event could not be built).
     */
    public static final class Health {
        public final String processId;
        public final String status;
        public final String reason;
        public final String durability = "NO_DURABILITY_ACKNOWLEDGMENT";
        public final String previousProcessLoss = "UNKNOWN";
        public final long observed,
                appended,
                synchronous,
                suppressed,
                dropped,
                deliveryFailures,
                queued,
                inFlight,
                capacity,
                firstGapSequence,
                lastGapSequence;

        public Health(ProviderEvents source) {
            processId = source.processId;
            observed = source.sequence.get();
            appended = source.appended.get();
            synchronous = source.synchronous.get();
            suppressed = source.suppressed.get();
            dropped = source.dropped.get();
            deliveryFailures = source.failures.get();
            queued = source.queue.size();
            inFlight = source.current == null ? 0 : 1;
            capacity = source.capacity;
            firstGapSequence = source.firstGap.get();
            lastGapSequence = source.lastGap.get();
            reason = source.stopped
                    ? "STOPPED"
                    : source.unavailable
                            ? "DELIVERY_UNAVAILABLE"
                            : source.callerRejected ? "LOG_REJECTED_LINE" : dropped > 0 ? "CAPTURE_FAILED" : "NONE";
            status = reason.equals("NONE") ? "HEALTHY" : "DEGRADED";
        }
    }

    @Override
    public void stop() throws InterruptedException {
        stopped = true;
        if (executor != null) {
            executor.shutdownNow();
            if (!executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                // The sink still holds the delivery thread and may never return, so a stop that wrote the queue
                // through the same sink could hang with it. Shutdown stays bounded: the queue is counted, not written.
                for (var left = queue.poll(); left != null; left = queue.poll()) gap((Long) left.get("sequence"));
                return;
            }
        }
        // What is still queued is written now, once each and in order: nothing delivers after this.
        for (var event = current != null ? current : queue.poll(); event != null; event = queue.poll()) {
            current = null;
            try {
                sink.append(output(event, ++attempt));
                appended.incrementAndGet();
            } catch (Throwable failure) {
                gap((Long) event.get("sequence"));
                rejected(failure);
            }
            attempt = 0;
        }
    }

    static String safe(String value) {
        if (value == null || value.isEmpty()) return "unknown";
        var out = new StringBuilder();
        for (int i = 0; i < Math.min(256, value.length()); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)
                    || Character.getType(c) == Character.FORMAT
                    || Character.getType(c) == Character.SURROGATE
                    || c == '\u2028'
                    || c == '\u2029'
                    || c == '\\'
                    || c == '"'
                    || c == '['
                    || c == ']') out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        if (value.length() > 256) out.append("…[truncated]");
        return out.toString();
    }
}
