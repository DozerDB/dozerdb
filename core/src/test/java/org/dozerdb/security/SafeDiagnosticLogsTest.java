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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.logging.Level;
import org.neo4j.logging.internal.SimpleLogService;
import org.neo4j.logging.log4j.Log4jLogProvider;

/**
 * The write failure the Bolt server attaches an undelivered failure to stays in use: the channel makes it the cause
 * of its later write failures. Which write fails first is a race for a real client, so the sequence is replayed
 * here against a real log provider.
 */
class SafeDiagnosticLogsTest {
    private static final String STATEMENT = "ALTER USER neo4j SET PASSWORD 'carried-password-canary'";

    private static final class Failed extends RuntimeException implements Status.HasStatus {
        Failed(String message) {
            super(message);
        }

        @Override
        public Status status() {
            return Status.Statement.SyntaxError;
        }
    }

    @Test
    void laterEntriesCarryingAnUndeliveredFailureAreLoggedByExceptionType() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));

        // As the server does: the failure is attached to the write failure, which is then logged.
        var writeFailure = new IOException("Broken pipe");
        writeFailure.addSuppressed(new IllegalStateException(new Failed("Invalid input: " + STATEMENT)));
        logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.protocol.common.fsm.response.NetworkResponseHandler")
                .warn("Unable to send error back to the client. " + writeFailure.getMessage(), writeFailure);

        var later = new IllegalStateException(
                "Response write failure", new ClosedChannelException().initCause(writeFailure));
        logs.getInternalLogProvider().getLog("bolt.connection").debug("[bolt-1] Terminating connection", later);
        logs.getInternalLogProvider().getLog("bolt.connection").info("[bolt-1] Terminating connection", later);
        logs.getInternalLogProvider().getLog("bolt.connection").error("[bolt-1] Terminating connection", later);
        logs.getUserLogProvider().getLog("bolt.accounting").warn("[bolt-1] Terminating connection", later);
        var wrapped = new RuntimeException("unrelated");
        wrapped.addSuppressed(later);
        logs.getUserLogProvider().getLog("elsewhere").warn("Reported elsewhere", wrapped);
        logs.getInternalLogProvider()
                .getLog("elsewhere")
                .warn("Unrelated failure", new IOException("unrelated-message"));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("carried-password-canary"), log);
        assertTrue(
                log.contains("Unable to send error back to the client: FAILURE [contents omitted; code: "
                        + "Neo.ClientError.Statement.SyntaxError, gql_status: 50N42, fatal: false]; write failure: "
                        + "java.io.IOException; failure types: java.lang.IllegalStateException, caused by "
                        + Failed.class.getName()),
                log);
        var types = " [exception contents omitted: java.lang.IllegalStateException, caused by "
                + "java.nio.channels.ClosedChannelException, caused by java.io.IOException]";
        for (var level : new String[] {"DEBUG", "INFO", "WARN", "ERROR"})
            assertTrue(
                    log.lines()
                            .anyMatch(line ->
                                    line.contains(level) && line.endsWith("[bolt-1] Terminating connection" + types)),
                    level + ": " + log);
        assertTrue(log.contains("Reported elsewhere [exception contents omitted: java.lang.RuntimeException]"), log);
        // An exception that carries no undelivered failure keeps its message and stack trace.
        assertTrue(log.contains("java.io.IOException: unrelated-message"), log);
        assertTrue(log.contains("\tat "), log);
    }

    /**
     * The Bolt client library hex-dumps a reply it ignores after a fatal channel error, at WARN, and puts the reply's
     * hex dump or the request's text into the codec exceptions it throws. A real client cannot fail the in-process
     * channel on purpose, so the library's entries are replayed here with its logger names and formats.
     */
    @Test
    void clientLibraryHexDumpsAndCodecFailuresAreLoggedWithoutContents() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));
        var hex = HexFormat.of().formatHex("record-value-canary".getBytes(StandardCharsets.UTF_8));
        var prefix = "[0x1a2b3c4d][local:1][bolt-7] ";
        var inbound = logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.connection.netty.impl.async.inbound.InboundMessageHandler");
        var outbound = logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.connection.netty.impl.async.outbound.OutboundMessageHandler");

        inbound.warn(
                prefix + "Message ignored because of the previous fatal error. Channel will be closed. Message:\n%s",
                hex);
        // Trace entries; the server maps the library's trace to debug.
        inbound.debug(prefix + "S: %s", hex);
        outbound.debug(prefix + "C: %s", hex);

        var decoding = new DecoderException(
                "Failed to read inbound message:\n" + hex + "\n", new IllegalStateException("unpacking failed"));
        logs.getInternalLogProvider()
                .getLog("org.neo4j.server.queryapi.QueryController")
                .error("Local driver failed to execute query", new RuntimeException(decoding));
        inbound.debug("Fatal error occurred in the pipeline", decoding);
        var encoding = new EncoderException(
                "Failed to write outbound message: RUN \"" + STATEMENT + "\" {} {}", new IllegalStateException());
        outbound.warn("Closing channel because of a failure", encoding);
        logs.getUserLogProvider().getLog("elsewhere").info("Reported elsewhere", new RuntimeException(encoding));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains(hex), log);
        assertFalse(log.contains("carried-password-canary"), log);
        assertTrue(
                log.contains(prefix + "Message ignored because of the previous fatal error. Channel will be closed. "
                        + "Message: [contents omitted]"),
                log);
        assertTrue(log.contains(prefix + "S: reply [contents omitted]"), log);
        assertTrue(log.contains(prefix + "C: String[contents omitted]"), log);
        assertTrue(
                log.contains("Local driver failed to execute query [exception contents omitted: "
                        + "java.lang.RuntimeException, caused by io.netty.handler.codec.DecoderException, caused by "
                        + "java.lang.IllegalStateException]"),
                log);
        assertTrue(
                log.contains("Fatal error occurred in the pipeline [exception contents omitted: "
                        + "io.netty.handler.codec.DecoderException, caused by java.lang.IllegalStateException]"),
                log);
        assertTrue(
                log.contains("Closing channel because of a failure [exception contents omitted: "
                        + "io.netty.handler.codec.EncoderException, caused by java.lang.IllegalStateException]"),
                log);
        assertTrue(
                log.contains("Reported elsewhere [exception contents omitted: java.lang.RuntimeException, caused by "
                        + "io.netty.handler.codec.EncoderException, caused by java.lang.IllegalStateException]"),
                log);
    }

    /**
     * The client's own codec failures are recognised without its message text: by a frame of the client's classes
     * in the exception or its causes, or by the client logger that writes them.
     */
    @Test
    void clientCodecFailuresAreRecognisedByTheirFramesAndLoggers() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));
        var controller = logs.getInternalLogProvider().getLog("org.neo4j.server.queryapi.QueryController");

        var thrownByClient = new DecoderException("reply-frame-canary");
        thrownByClient.setStackTrace(new StackTraceElement[] {
            new StackTraceElement(
                    "org.neo4j.bolt.connection.netty.impl.async.inbound.InboundMessageHandler",
                    "channelRead0",
                    "InboundMessageHandler.java",
                    83)
        });
        controller.error("Thrown by the client", new RuntimeException(thrownByClient));
        var causeInPipeline = new IllegalStateException("Unexpected response message: pipeline-canary");
        causeInPipeline.setStackTrace(new StackTraceElement[] {
            new StackTraceElement(
                    "org.neo4j.server.queryapi.driver.boltmessage.pipeline.InboundMessageDecoder",
                    "decode",
                    "InboundMessageDecoder.java",
                    63)
        });
        controller.error("Wrapped by Netty", new DecoderException(causeInPipeline));
        logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.connection.netty.impl.logging.ChannelErrorLogger")
                .error("On a client logger", new EncoderException("client-logger-canary"));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("canary"), log);
        assertTrue(
                log.contains("Thrown by the client [exception contents omitted: java.lang.RuntimeException, caused by "
                        + "io.netty.handler.codec.DecoderException]"),
                log);
        assertTrue(
                log.contains("Wrapped by Netty [exception contents omitted: io.netty.handler.codec.DecoderException, "
                        + "caused by java.lang.IllegalStateException]"),
                log);
        assertTrue(
                log.contains(
                        "On a client logger [exception contents omitted: io.netty.handler.codec.EncoderException]"),
                log);
    }

    /**
     * The Bolt server's own codec failures keep Neo4j's diagnostics: their frames are the server's and their messages
     * do not name the client's inbound or outbound messages.
     */
    @Test
    void boltServerCodecFailuresKeepTheirMessageAndStackTrace() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));

        logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.protocol.common.handler.HouseKeeperHandler")
                .error(
                        "Fatal error occurred when handling a client connection: [id: 0x1a2b3c4d]",
                        new DecoderException(new IllegalStateException("server-handler-failure")));
        logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.negotiation.handler.ModernProtocolHandshakeHandler")
                .debug(
                        "Failed Bolt handshake: Malformed negotiation payload received.",
                        new DecoderException("malformed-negotiation-payload"));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("exception contents omitted"), log);
        assertTrue(log.contains("Fatal error occurred when handling a client connection: [id: 0x1a2b3c4d]"), log);
        assertTrue(
                log.contains("io.netty.handler.codec.DecoderException: "
                        + "java.lang.IllegalStateException: server-handler-failure"),
                log);
        assertTrue(log.contains("Failed Bolt handshake: Malformed negotiation payload received."), log);
        assertTrue(log.contains("io.netty.handler.codec.DecoderException: malformed-negotiation-payload"), log);
        assertTrue(log.contains("\tat " + SafeDiagnosticLogsTest.class.getName()), log);
    }

    /**
     * A failure handed over as a format argument, as Netty's loggers and the driver's logger do, is held to the same
     * rule. A lone exception argument is passed in an array, as those loggers pass it, so the varargs overload is used.
     */
    @Test
    void failuresPassedAsFormatArgumentsAreLoggedByExceptionType() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));
        var hex = HexFormat.of().formatHex("argument-canary".getBytes(StandardCharsets.UTF_8));
        var decoding = new DecoderException(
                "Failed to read inbound message:\n" + hex + "\n", new IllegalStateException("unpacking failed"));
        var netty = logs.getInternalLogProvider().getLog("io.netty.channel.DefaultChannelPipeline");

        netty.warn("%s%n%s", "An exceptionCaught() event was fired", decoding);
        netty.debug("Pipeline failure: %s", new Object[] {new RuntimeException(decoding)});
        logs.getInternalLogProvider()
                .getLog("org.neo4j.bolt.connection.netty.impl.async.inbound.InboundMessageHandler")
                .debug("[0x1a2b3c4d][local:1][bolt-7] Pipeline failure: %s", new Object[] {decoding});
        netty.info("%s: %s", "Unrelated", new IllegalStateException("unrelated-argument"));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains(hex), log);
        var types = "io.netty.handler.codec.DecoderException, caused by java.lang.IllegalStateException]";
        assertTrue(
                log.contains("An exceptionCaught() event was fired" + System.lineSeparator()
                        + "[exception contents omitted: " + types),
                log);
        assertTrue(
                log.contains("Pipeline failure: [exception contents omitted: java.lang.RuntimeException, caused by "
                        + types),
                log);
        assertTrue(log.contains("[bolt-7] Pipeline failure: [exception contents omitted: " + types), log);
        assertTrue(log.contains("Unrelated: java.lang.IllegalStateException: unrelated-argument"), log);
    }

    /** An exception whose message cannot be read is logged by exception type. */
    @Test
    void unreadableExceptionsFailClosed() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));

        var unreadable = new IllegalStateException() {
            @Override
            public String getMessage() {
                throw new UnsupportedOperationException("unreadable");
            }
        };
        logs.getInternalLogProvider()
                .getLog("elsewhere")
                .warn("Unreadable", new RuntimeException("wrapper", unreadable));
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertTrue(
                log.contains("Unreadable [exception contents omitted: java.lang.RuntimeException, caused by "
                        + unreadable.getClass().getName() + "]"),
                log);
    }

    /**
     * An exception graph too large to walk is logged by exception type, whether or not a carrier is in memory. Run
     * alone, no carrier is.
     */
    @Test
    void oversizedExceptionGraphsFailClosed() {
        var out = new ByteArrayOutputStream();
        var provider = new Log4jLogProvider(out, Level.DEBUG);
        var logs = SafeDiagnosticLogs.wrap(new SimpleLogService(provider));

        Throwable oversized = new IllegalStateException("past-the-bound-canary");
        for (int i = 0; i < 70; i++) oversized = new RuntimeException("level " + i, oversized);
        logs.getInternalLogProvider().getLog("elsewhere").warn("Oversized", oversized);
        provider.close();

        var log = out.toString(StandardCharsets.UTF_8);
        assertFalse(log.contains("past-the-bound-canary"), log);
        assertTrue(log.contains("Oversized [exception contents omitted: java.lang.RuntimeException, caused by "), log);
    }
}
