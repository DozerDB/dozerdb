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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings;
import org.neo4j.configuration.connectors.BoltConnectorInternalSettings.ProtocolLoggingMode;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4jBuilder;

/**
 * Bolt protocol logging outside the hardened profile, driven by a real driver: replies keep their type and
 * non-sensitive metadata, never their contents, because a reply can quote the statement and its password literal.
 */
class ProtocolLogRepliesIntegrationTest {
    private static final String PASSWORD = "reply-password-canary-129";
    private static final String VALUE = "reply-value-canary-129";

    @ParameterizedTest
    @EnumSource(ProtocolLoggingMode.class)
    void replyContentsStayOutOfEveryLogFile(
            ProtocolLoggingMode mode, @TempDir(cleanup = CleanupMode.ON_SUCCESS) Path home) throws Exception {
        String gqlStatus;
        try (var server = protocolLogging(home, mode).withDisabledServer().build()) {
            try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.none())) {
                try (var system = driver.session(SessionConfig.forDatabase("system"))) {
                    // A syntax error FAILURE quotes the statement line, password literal included; the RUN's
                    // pipelined PULL is answered with IGNORED.
                    var failure = assertThrows(ClientException.class, () -> system.run(
                                    "ALTER USER neo4j SET PASSWORD '" + PASSWORD + "' SET STATUS BOGUS")
                            .consume());
                    assertTrue(failure.getMessage().contains(PASSWORD), "Clients still receive the full failure");
                    assertEquals("Neo.ClientError.Statement.SyntaxError", failure.code());
                    gqlStatus = failure.gqlStatus();
                    assertEquals("50N42", gqlStatus, "the GQLSTATUS the public page shows for this entry");
                }
                try (var graph = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    // The SUCCESS reply names the unaliased column after the literal; the RECORD carries it.
                    var record = graph.run("RETURN '" + VALUE + "'").single();
                    assertEquals(VALUE, record.get(0).asString(), "Clients still receive the full record");
                    assertEquals("'" + VALUE + "'", record.keys().get(0));
                }
            }
        }

        var log = logsWithoutSecrets(home);
        if (mode.isLoggingDecodedTraffic()) {
            assertTrue(
                    log.contains("<<< SUCCESS [contents omitted; metadata keys: fields, t_first]"),
                    "RUN SUCCESS logged with its sorted metadata key names only");
            assertTrue(
                    log.contains(
                            "<<< FAILURE [contents omitted; code: Neo.ClientError.Statement.SyntaxError, gql_status: "
                                    + gqlStatus + ", fatal: false]"),
                    "FAILURE type, status code, GQLSTATUS and fatal flag logged");
            assertTrue(log.lines().anyMatch(line -> line.endsWith("<<< IGNORED")), "IGNORED logged bare");
            assertTrue(log.contains(">>> RunMessage[contents omitted]"), "request type logged");
        } else {
            assertFalse(log.contains("<<< SUCCESS"), "RAW mode logs no decoded replies");
        }
        // Records reach the decoded logger pre-encoded and every message reaches the raw logger as bytes: both are
        // logged as a sized blob with the bytes omitted.
        assertTrue(log.contains("<<< Blob ("), "outbound blobs logged");
        assertTrue(log.contains("bytes): [contents omitted]"), "blob contents omitted");
    }

    private static Neo4jBuilder protocolLogging(Path home, ProtocolLoggingMode mode) throws Exception {
        var config = home.resolve("logs.xml");
        Files.writeString(
                config,
                """
            <Configuration status="ERROR"><Appenders>
              <File name="All" fileName="%s"><PatternLayout pattern="%%c %%m%%n"/></File>
            </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="All"/></Root></Loggers></Configuration>
            """
                        .formatted(home.resolve("diagnostics.log")));
        return DozerDbBuilders.newInProcessBuilder(home.resolve("server"))
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config)
                .withConfig(BoltConnectorInternalSettings.protocol_logging, true)
                .withConfig(BoltConnectorInternalSettings.protocol_logging_mode, mode);
    }

    /** Scans every file the server left, store included, and returns the diagnostic log. */
    private static String logsWithoutSecrets(Path home) throws Exception {
        List<String> leaks = new ArrayList<>();
        try (var files = Files.walk(home)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (var secret : List.of(PASSWORD, VALUE, "|00000000|"))
                    if (text.contains(secret)) leaks.add(home.relativize(file) + " contains " + secret);
            }
        }
        assertEquals(List.of(), leaks);
        return Files.readString(home.resolve("diagnostics.log"));
    }
}
