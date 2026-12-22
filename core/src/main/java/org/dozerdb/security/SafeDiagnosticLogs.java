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

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.apache.logging.log4j.Logger;
import org.neo4j.bolt.protocol.common.message.request.RequestMessage;
import org.neo4j.bolt.protocol.common.message.response.FailureMessage;
import org.neo4j.bolt.protocol.common.message.response.IgnoredMessage;
import org.neo4j.bolt.protocol.common.message.response.ResponseMessage;
import org.neo4j.bolt.protocol.common.message.response.SuccessMessage;
import org.neo4j.logging.AbstractLogProvider;
import org.neo4j.logging.InternalLog;
import org.neo4j.logging.InternalLogProvider;
import org.neo4j.logging.Neo4jLogMessage;
import org.neo4j.logging.internal.AbstractLogService;
import org.neo4j.logging.internal.LogService;

/**
 * Protocol message bodies are secrets, even in DEBUG: a request carries credentials and query text, and a reply can
 * quote the failing statement with its password literal. Preserve message type, non-sensitive reply metadata, timing
 * and connection diagnostics. This covers the Bolt server's loggers, the failure it could not deliver, and the Bolt
 * client library the Query API reaches the server with, including the hex dumps and codec failures that library writes
 * and throws.
 */
final class SafeDiagnosticLogs {
    /** The Bolt client library logs each message it sends as {@code C: ...} and each reply as {@code S: ...}. */
    private static final String CLIENT_LOGGERS = "org.neo4j.bolt.connection.";

    private static final String RESPONSE_HANDLER = "org.neo4j.bolt.protocol.common.fsm.response.NetworkResponseHandler";
    private static final String UNDELIVERED = "Unable to send error back to the client";
    private static final String OMITTED = "[contents omitted]";
    private static final String TYPES_ONLY = "%s [exception contents omitted: %s]";

    /** The client library's warning about a reply it ignores after a fatal channel error ends with its hex dump. */
    private static final String IGNORED_REPLY = "Message:\n%s";

    /**
     * Netty's decoding and encoding failures. The client library throws them with a reply's hex dump or a request's
     * text in the message, and Netty wraps a handler's failure in them with the cause's message. The Bolt server
     * throws them too; those keep Neo4j's diagnostics, so only the client's own count.
     */
    private static final String CODEC_FAILURE = "io.netty.handler.codec.CodecException";

    /** The client library's codec failures name the message they failed on. */
    private static final List<String> CODEC_MESSAGES = List.of("inbound message:", "outbound message:");

    /** The client library, and the Query API's own pipeline in front of it, whose frames mark a client failure. */
    private static final List<String> CLIENT_CLASSES = List.of(CLIENT_LOGGERS, "org.neo4j.server.queryapi.driver.");

    /**
     * Write failures the server attached an undelivered failure to. The channel keeps such an exception as the cause
     * of its later write failures, so any later entry may carry it. Throwables do not override equals, so membership
     * is by identity.
     */
    private static final Set<Throwable> CARRIERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** Bounds the walk over one logged exception's causes and suppressed exceptions. */
    private static final int MAX_EXCEPTIONS = 64;

    private SafeDiagnosticLogs() {}

    static LogService wrap(LogService service) {
        return new AbstractLogService() {
            private final InternalLogProvider internal = provider(service.getInternalLogProvider());
            private final InternalLogProvider user = provider(service.getUserLogProvider());

            @Override
            public InternalLogProvider getInternalLogProvider() {
                return internal;
            }

            @Override
            public InternalLogProvider getUserLogProvider() {
                return user;
            }
        };
    }

    private static InternalLogProvider provider(InternalLogProvider source) {
        return new AbstractLogProvider<InternalLog>() {
            @Override
            protected InternalLog buildLog(Class<?> type) {
                return safe(source.getLog(type), type.getName());
            }

            @Override
            protected InternalLog buildLog(String name) {
                return safe(source.getLog(name), name);
            }
        };
    }

    private static InternalLog safe(InternalLog source, String loggerName) {
        boolean client = loggerName.startsWith(CLIENT_LOGGERS);
        return new ForwardingLog(source) {
            @Override
            public void debug(String format, Object... args) {
                if (client) {
                    var entry = clientEntry(format, facts(args, client));
                    source.debug(entry.format(), entry.args());
                } else source.debug(format, facts(args, client));
            }

            @Override
            public void info(String format, Object... args) {
                if (loggerName.equals("org.neo4j.configuration.Config")
                        && format.equals("%s changed to %s, by %s")
                        && args != null
                        && args.length == 3) {
                    // The author of the change names the calling user, whose name an identity provider may supply.
                    source.info(
                            "%s changed to [value omitted], by %s",
                            args[0], args[2] instanceof String author ? OperatorText.escape(author) : args[2]);
                } else if (loggerName.equals("org.neo4j.bolt.protocol.common.handler.ProtocolLoggingHandler")
                        && format.equals("[%s] %s Blob (%d bytes):\n%s")
                        && args != null
                        && args.length == 4) {
                    source.info("[%s] %s Blob (%d bytes): " + OMITTED, args[0], args[1], args[2]);
                } else source.info(format, facts(args, client));
            }

            @Override
            public void warn(String format, Object... args) {
                if (client && format != null && format.endsWith(IGNORED_REPLY))
                    source.warn(format.substring(0, format.length() - IGNORED_REPLY.length()) + "Message: %s", OMITTED);
                else source.warn(format, facts(args, client));
            }

            /**
             * The failure a disconnected client never read arrives as the suppressed exception of the write failure,
             * and its message can quote the statement: log what the reply would have been logged as instead, and the
             * class names of the failure's cause chain so a server-side error can still be traced.
             */
            @Override
            public void warn(String message, Throwable throwable) {
                if (loggerName.equals(RESPONSE_HANDLER)
                        && message != null
                        && message.startsWith(UNDELIVERED)
                        && throwable != null) {
                    CARRIERS.add(throwable);
                    var failures = throwable.getSuppressed();
                    var writeFailure = throwable.getClass().getName();
                    if (failures.length == 0)
                        source.warn(UNDELIVERED + ": FAILURE %s; write failure: %s", OMITTED, writeFailure);
                    else {
                        var failure = failures[failures.length - 1];
                        source.warn(
                                UNDELIVERED + ": %s; write failure: %s; failure types: %s",
                                reply(org.neo4j.bolt.protocol.common.message.Error.from(failure)
                                        .asBoltMessage()),
                                writeFailure,
                                types(failure));
                    }
                } else if (carries(throwable, client)) source.warn(TYPES_ONLY, message, types(throwable));
                else source.warn(message, throwable);
            }

            @Override
            public void debug(String message, Throwable throwable) {
                if (carries(throwable, client)) source.debug(TYPES_ONLY, message, types(throwable));
                else source.debug(message, throwable);
            }

            @Override
            public void info(String message, Throwable throwable) {
                if (carries(throwable, client)) source.info(TYPES_ONLY, message, types(throwable));
                else source.info(message, throwable);
            }

            @Override
            public void error(String message, Throwable throwable) {
                if (carries(throwable, client)) source.error(TYPES_ONLY, message, types(throwable));
                else source.error(message, throwable);
            }

            @Override
            public void error(Neo4jLogMessage message, Throwable throwable) {
                if (carries(throwable, client))
                    source.error(TYPES_ONLY, message.getFormattedMessage(), types(throwable));
                else source.error(message, throwable);
            }

            @Override
            public void error(String format, Object... args) {
                source.error(format, facts(args, client));
            }
        };
    }

    /**
     * Whether a security-log sink would write an INFO entry. Neo4j 5.26's {@link InternalLog} exposes only the
     * debug level; the server's own logs are Log4j loggers, reached here through the wrapper above. A log that is
     * not a Log4j logger (a test double) is treated as enabled.
     */
    static boolean infoEnabled(InternalLog log) {
        while (log instanceof ForwardingLog forwarding) log = forwarding.source;
        return !(log instanceof Logger logger) || logger.isInfoEnabled();
    }

    /** Whether a security-log sink would write an ERROR entry, the level of a failed login or a denial. */
    static boolean errorEnabled(InternalLog log) {
        while (log instanceof ForwardingLog forwarding) log = forwarding.source;
        return !(log instanceof Logger logger) || logger.isErrorEnabled();
    }

    /**
     * A format argument keeps what an entry of its kind keeps: a message its type and metadata, an exception its
     * message and stack trace unless {@link #carries} says otherwise. Netty's own loggers hand exceptions over this way.
     */
    private static Object[] facts(Object[] args, boolean client) {
        if (args == null) return null;
        Object[] result = null;
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof RequestMessage request) {
                if (result == null) result = args.clone();
                result[i] = request.getClass().getSimpleName() + OMITTED;
            } else if (args[i] instanceof ResponseMessage reply) {
                if (result == null) result = args.clone();
                result[i] = reply(reply);
            } else if (args[i] instanceof Throwable failure && carries(failure, client)) {
                if (result == null) result = args.clone();
                result[i] = "[exception contents omitted: " + types(failure) + "]";
            }
        }
        return result == null ? args : result;
    }

    /**
     * Whether the exception, through its causes or suppressed exceptions, reaches a recorded carrier or a failure of
     * the client library. When in doubt it does: a graph too large to walk, or an exception that cannot be read.
     */
    private static boolean carries(Throwable throwable, boolean client) {
        if (throwable == null) return false;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> pending = new ArrayList<>();
        pending.add(throwable);
        try {
            while (!pending.isEmpty()) {
                var next = pending.remove(pending.size() - 1);
                if (next == null || seen.contains(next)) continue;
                if (seen.size() == MAX_EXCEPTIONS) return true;
                seen.add(next);
                if (CARRIERS.contains(next) || clientFailure(next, client)) return true;
                pending.add(next.getCause());
                Collections.addAll(pending, next.getSuppressed());
            }
            return false;
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * The client library's own codec failures name the message they failed on, or are written by its loggers, or
     * were thrown through its classes. The Bolt server's codec failures are none of these.
     */
    private static boolean clientFailure(Throwable throwable, boolean client) {
        var message = throwable.getMessage();
        if (message != null && CODEC_MESSAGES.stream().anyMatch(message::contains)) return true;
        return codecFailure(throwable) && (client || thrownByClient(throwable));
    }

    /** Matched by class name: the codec classes belong to whichever Netty version the server ships. */
    private static boolean codecFailure(Throwable throwable) {
        for (Class<?> type = throwable.getClass(); type != null; type = type.getSuperclass())
            if (type.getName().equals(CODEC_FAILURE)) return true;
        return false;
    }

    /**
     * Whether a frame of the exception or of its causes belongs to the client. Netty wraps a handler's failure in a
     * codec exception thrown from Netty's own frames, so the cause can hold the client's frame instead.
     */
    private static boolean thrownByClient(Throwable throwable) {
        var cause = throwable;
        for (int depth = 0; cause != null && depth < MAX_EXCEPTIONS; depth++, cause = cause.getCause())
            for (var frame : cause.getStackTrace())
                for (var prefix : CLIENT_CLASSES) if (frame.getClassName().startsWith(prefix)) return true;
        return false;
    }

    /** The cause chain by class name, without messages or stack traces. */
    private static String types(Throwable throwable) {
        var types = new StringBuilder(throwable.getClass().getName());
        try {
            var cause = throwable.getCause();
            for (int depth = 1; cause != null && depth < MAX_EXCEPTIONS; depth++, cause = cause.getCause())
                types.append(", caused by ").append(cause.getClass().getName());
        } catch (RuntimeException unreadable) {
            types.append(", caused by [unreadable]");
        }
        return types.toString();
    }

    private record Entry(String format, Object[] args) {}

    /**
     * Handshake entries carry versions and capabilities only and stay whole. A request keeps its type, a reply its
     * type and what {@link #reply} keeps of it, as far as the library hands it over: records arrive as text, so their
     * size is not known here.
     */
    private static Entry clientEntry(String format, Object[] args) {
        if (format == null || args == null || args.length == 0) return new Entry(format, args);
        int reply = format.lastIndexOf("S: ");
        int request = format.lastIndexOf("C: ");
        int at = Math.max(reply, request) + 3;
        if (at < 3 || format.startsWith("[Bolt Handshake", at)) return new Entry(format, args);
        if (request > reply) {
            var types = new Object[args.length];
            for (int i = 0; i < args.length; i++)
                types[i] = (args[i] == null ? "null" : args[i].getClass().getSimpleName()) + OMITTED;
            return new Entry(format, types);
        }
        String head = format.substring(0, at);
        String type = format.substring(at).replaceFirst("(?s)[^A-Z_].*", "");
        if (type.equals("SUCCESS") && args[0] instanceof Map<?, ?> metadata)
            return new Entry(head + "%s", new Object[] {success(metadata.keySet())});
        if (type.equals("FAILURE") && args[0] instanceof String code)
            return new Entry(head + "FAILURE [contents omitted; code: %s]", new Object[] {code});
        return new Entry(head + (type.isEmpty() ? "reply" : type) + " %s", new Object[] {OMITTED});
    }

    private static final String ABSENT = "absent";

    /**
     * Metadata keys, status codes and counts are protocol vocabulary; values and messages may echo client input. Keys
     * are sorted so an entry does not depend on the metadata map's iteration order.
     */
    private static String reply(ResponseMessage reply) {
        if (reply instanceof SuccessMessage success)
            return success(success.meta().keySet());
        if (reply instanceof FailureMessage failure) {
            var metadata = failure.metadata();
            var status = metadata == null ? null : metadata.status();
            var gqlStatus = metadata == null ? null : metadata.gqlStatus();
            return "FAILURE [contents omitted; code: "
                    + (status == null ? ABSENT : status.code().serialize())
                    + ", gql_status: " + (gqlStatus == null ? ABSENT : gqlStatus)
                    + ", fatal: " + failure.fatal() + "]";
        }
        if (reply instanceof IgnoredMessage) return "IGNORED";
        return reply.getClass().getSimpleName() + OMITTED;
    }

    /** A SUCCESS reply by the names of its metadata entries, sorted, without their values. */
    private static String success(Iterable<?> metadataKeys) {
        List<String> keys = new ArrayList<>();
        metadataKeys.forEach(key -> keys.add(String.valueOf(key)));
        keys.sort(null);
        return "SUCCESS [contents omitted; metadata keys: " + String.join(", ", keys) + "]";
    }
}
