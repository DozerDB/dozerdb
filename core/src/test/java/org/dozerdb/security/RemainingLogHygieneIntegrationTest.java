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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4jBuilder;

/**
 * Diagnostics outside protocol logging, driven by real clients with every logger at DEBUG: a failure the server could
 * not deliver and the Query API's in-process Bolt client keep message types, status codes and counts, never the
 * statement, its parameters or record values.
 */
class RemainingLogHygieneIntegrationTest {
    private static final String PASSWORD = "statement-password-canary";
    private static final String PARAMETER = "parameter-canary";
    private static final String VALUE = "record-value-canary";
    private static final String SYNTAX_ERROR = "Neo.ClientError.Statement.SyntaxError";
    private static final String UNDELIVERED = "Unable to send error back to the client";

    @Test
    void failureTheClientNeverReadIsLoggedByStatusOnly(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path home)
            throws Exception {
        var diagnostics = home.resolve("diagnostics.log");
        String gqlStatus;
        try (var server = allDebug(home).withDisabledServer().build()) {
            try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                    var system = driver.session(SessionConfig.forDatabase("system"))) {
                var failure = assertThrows(
                        ClientException.class, () -> system.run(failing(0)).consume());
                assertTrue(failure.getMessage().contains(PASSWORD), "A connected client receives the full failure");
                assertEquals(SYNTAX_ERROR, failure.code());
                gqlStatus = failure.gqlStatus();
            }
            // The connection reset arrives with the RUN; the server fails the statement and finds the channel
            // closed. Whether the write loses the race is up to the scheduler, so the client retries, sweeping the
            // delay before the reset. A write that reaches the broken socket itself is rarer (about one attempt in
            // two hundred): its failure becomes the cause of the channel's later write failures, so entries for
            // the pipelined RESET carry the statement too. The client keeps trying for that case as well; the scan
            // below covers it whenever it occurs.
            // On a loaded machine the server may not have read the RUN when a reset this early arrives, and then it
            // has nothing to send. So while no failure at all went undelivered, the client keeps trying up to the
            // wait limit, sweeping ever longer delays (up to 125 ms).
            long limit = 0;
            for (int attempt = 1; !carriedFailureLogged(diagnostics); attempt++) {
                long delay = attempt % 40 * 25_000L;
                if (attempt > 600) {
                    if (limit == 0) limit = WaitLimit.deadline();
                    if (Files.readString(diagnostics).contains(UNDELIVERED) || WaitLimit.reached(limit)) break;
                    delay <<= attempt / 40 % 8;
                }
                runThenReset(server.boltURI(), failing(attempt), delay);
                if (attempt % 20 == 0) Thread.sleep(100);
            }
            Thread.sleep(500);
        }

        var log = logsWithoutSecrets(home);
        assertTrue(log.contains(UNDELIVERED), "the undelivered failure is still reported");
        var className = "[\\w$]+(\\.[\\w$]+)+";
        var warning = Pattern.compile(Pattern.quote(UNDELIVERED + ": FAILURE [contents omitted; code: " + SYNTAX_ERROR
                        + ", gql_status: " + gqlStatus + ", fatal: false]; write failure: ")
                + className + "; failure types: " + className + "(, caused by " + className + ")*$");
        assertTrue(
                log.lines().anyMatch(line -> warning.matcher(line).find()),
                "status code, GQLSTATUS, the write failure's type and the failure's class names logged");
        assertFalse(log.contains("Suppressed: org.neo4j.bolt."), "the undelivered failure's exception is not printed");
    }

    /** Whether a later entry carried the undelivered failure: masked, or (unprotected) with the statement. */
    private static boolean carriedFailureLogged(Path diagnostics) throws Exception {
        var log = Files.readString(diagnostics);
        return log.contains(UNDELIVERED) && (log.contains("[exception contents omitted: ") || log.contains(PASSWORD));
    }

    @Test
    void queryApiClientLogsMessageTypesOnly(@TempDir(cleanup = CleanupMode.ON_SUCCESS) Path home) throws Exception {
        var mapper = new ObjectMapper();
        var http = HttpClient.newHttpClient();
        try (var server = allDebug(home).build()) {
            var records = post(
                    http,
                    server.httpURI().resolve("db/neo4j/query/v2"),
                    mapper.writeValueAsString(Map.of(
                            "statement",
                            "RETURN '" + VALUE + "' AS v, $p AS p",
                            "parameters",
                            Map.of("p", PARAMETER))));
            assertEquals(202, records.statusCode(), records.body());
            assertTrue(records.body().contains(VALUE), "Clients still receive the record");
            assertTrue(records.body().contains(PARAMETER), "Clients still receive the parameter value");

            var failure = post(
                    http,
                    server.httpURI().resolve("db/system/query/v2"),
                    mapper.writeValueAsString(Map.of("statement", failing(0))));
            assertEquals(400, failure.statusCode(), failure.body());
            assertTrue(failure.body().contains(PASSWORD), "Clients still receive the full failure");
            assertTrue(failure.body().contains(SYNTAX_ERROR), failure.body());
        }

        var log = logsWithoutSecrets(home);
        assertTrue(log.lines().anyMatch(line -> line.endsWith("S: RECORD [contents omitted]")), "record logged bare");
        assertTrue(
                log.lines()
                        .anyMatch(
                                line -> line.endsWith("S: SUCCESS [contents omitted; metadata keys: fields, t_first]")),
                "RUN SUCCESS logged with its sorted metadata key names only");
        assertTrue(
                log.lines()
                        .anyMatch(line -> line.endsWith("S: FAILURE [contents omitted; code: " + SYNTAX_ERROR + "]")),
                "FAILURE logged by status code");
        assertTrue(log.lines().anyMatch(line -> line.endsWith("S: IGNORED")), "IGNORED logged bare");
        assertTrue(log.contains("C: RunWithMetadataMessage[contents omitted]"), "request logged by type");
        assertTrue(log.contains("C: HelloMessage[contents omitted]"), "request logged by type");
        assertTrue(log.contains("C: [Bolt Handshake] [0x6060b017, "), "handshake entries stay whole");
    }

    private static String failing(int attempt) {
        // A syntax error quotes the statement line, password literal included.
        return "ALTER USER neo4j SET PASSWORD '" + PASSWORD + "' SET STATUS BOGUS" + attempt;
    }

    private static HttpResponse<String> post(HttpClient http, URI uri, String body) throws Exception {
        return http.send(
                HttpRequest.newBuilder(uri)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * A Bolt 5.1 client that logs on, pipelines a RUN on the system database and a RESET, and resets the connection
     * unread.
     */
    private static void runThenReset(URI bolt, String statement, long delayNanos) throws Exception {
        try (var socket = new Socket(bolt.getHost(), bolt.getPort())) {
            socket.setTcpNoDelay(true);
            // Closing sends a reset, not an orderly shutdown, so the server's write fails.
            socket.setSoLinger(true, 0);
            var out = socket.getOutputStream();
            var in = new DataInputStream(socket.getInputStream());
            out.write(new byte[] {0x60, 0x60, (byte) 0xB0, 0x17, 0, 0, 1, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            out.flush();
            in.readFully(new byte[4]);
            out.write(message(0x01, map("user_agent", "log-hygiene-client/1")));
            out.write(message(0x6A, map("scheme", "none")));
            out.flush();
            skipReply(in);
            skipReply(in);
            var pipelined = new ByteArrayOutputStream();
            pipelined.writeBytes(message(0x10, string(statement), new byte[] {(byte) 0xA0}, map("db", "system")));
            pipelined.writeBytes(message(0x0F));
            out.write(pipelined.toByteArray());
            out.flush();
            for (long sent = System.nanoTime(); System.nanoTime() - sent < delayNanos; ) Thread.onSpinWait();
        }
    }

    private static void skipReply(DataInputStream in) throws Exception {
        for (int size = in.readUnsignedShort(); size > 0; size = in.readUnsignedShort()) in.readFully(new byte[size]);
    }

    private static byte[] message(int tag, byte[]... fields) {
        var body = new ByteArrayOutputStream();
        body.write(0xB0 | fields.length);
        body.write(tag);
        for (var field : fields) body.writeBytes(field);
        var chunked = new ByteArrayOutputStream();
        chunked.write(body.size() >> 8);
        chunked.write(body.size());
        chunked.writeBytes(body.toByteArray());
        chunked.write(0);
        chunked.write(0);
        return chunked.toByteArray();
    }

    private static byte[] map(String key, String value) {
        var map = new ByteArrayOutputStream();
        map.write(0xA1);
        map.writeBytes(string(key));
        map.writeBytes(string(value));
        return map.toByteArray();
    }

    private static byte[] string(String text) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        var string = new ByteArrayOutputStream();
        if (bytes.length < 16) string.write(0x80 | bytes.length);
        else {
            string.write(0xD1);
            string.write(bytes.length >> 8);
            string.write(bytes.length);
        }
        string.writeBytes(bytes);
        return string.toByteArray();
    }

    private static Neo4jBuilder allDebug(Path home) throws Exception {
        var config = home.resolve("logs.xml");
        Files.writeString(
                config,
                """
            <Configuration status="ERROR"><Appenders>
              <File name="All" fileName="%s"><PatternLayout pattern="%%c %%p %%m%%n"/></File>
            </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="All"/></Root></Loggers></Configuration>
            """
                        .formatted(home.resolve("diagnostics.log")));
        return DozerDbBuilders.newInProcessBuilder(home.resolve("server"))
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config);
    }

    /** Scans every file the server left, store included, and returns the diagnostic log. */
    private static String logsWithoutSecrets(Path home) throws Exception {
        List<String> leaks = new ArrayList<>();
        try (var files = Files.walk(home)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (var secret : List.of(PASSWORD, PARAMETER, VALUE))
                    if (text.contains(secret)) leaks.add(home.relativize(file) + " contains " + secret);
            }
        }
        assertEquals(List.of(), leaks);
        return Files.readString(home.resolve("diagnostics.log"));
    }
}
