/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.querylog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.GraphDatabaseSettings.ObfuscateLiteralsFormat;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.Neo4j;

/**
 * The query log fails closed for a statement that has no obfuscated view, one refused in parsing or semantic analysis:
 * its text is withheld behind a fixed marker, every parameter value is replaced by the obfuscation placeholder with its
 * name kept, and the failure is written as its GQLSTATUS code and position without Neo4j's message (which quotes the
 * statement) or a stack trace.
 * The client still receives Neo4j's full error. Each statement carries a secret, as a literal or as a parameter, and
 * goes in over Bolt, over the Query API and over the transactional endpoint, under every combination of
 * {@code obfuscate_literals}, {@code obfuscate_literals_format}, {@code obfuscate_errors} and
 * {@code parameter_logging_enabled}; no log file of the server ({@code query.log}, the security log, {@code debug.log}, {@code neo4j.log}, {@code http.log}) may then contain it.
 */
class WithheldEntryIT {

    /** What the text segment of a statement without an obfuscated view carries. */
    static final String WITHHELD = "<query text withheld: the statement could not be obfuscated>";

    private static final String ADMIN_PASSWORD = "withheld-admin-password";
    private static final Pattern FAIL_CLOSED_REASON =
            Pattern.compile(" - [0-9A-Z]{5}: error: [^()\n]+( \\(line \\d+, column \\d+, offset \\d+\\))?$");

    private static Neo4j neo4j;
    private static Driver driver;
    private static HttpClient http;
    private static QueryLogFile queryLog;

    @BeforeAll
    static void startServerWithAuthenticationBoltAndHttp() {
        neo4j = QueryLogServers.startWithWebServer(
                builder -> builder.withConfig(GraphDatabaseSettings.auth_enabled, true));
        try (Driver bootstrap = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                Session system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN_PASSWORD + "'")
                    .consume();
        }
        driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
        try (Session system = driver.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER withheld_target SET PASSWORD 'withheld-target-password' CHANGE NOT REQUIRED")
                    .consume();
        }
        http = HttpClient.newHttpClient();
        queryLog = QueryLogFile.of(neo4j);
    }

    @AfterAll
    static void stopServer() {
        if (driver != null) {
            driver.close();
        }
        if (neo4j != null) {
            neo4j.close();
        }
    }

    /** One combination of the four settings that shape an entry's text, parameters and failure. */
    record Settings(
            boolean obfuscateLiterals,
            ObfuscateLiteralsFormat format,
            boolean obfuscateErrors,
            boolean parameterLogging) {

        void apply() {
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_literals, obfuscateLiterals);
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_literals_format, format);
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_errors, obfuscateErrors);
            QueryLogServers.setDynamic(
                    neo4j, GraphDatabaseSettings.log_queries_parameter_logging_enabled, parameterLogging);
        }

        static Settings defaults() {
            return new Settings(false, ObfuscateLiteralsFormat.ASTERISK, false, true);
        }
    }

    static Stream<Settings> everyCombination() {
        List<Settings> all = new ArrayList<>();
        for (boolean literals : new boolean[] {false, true}) {
            for (ObfuscateLiteralsFormat format : ObfuscateLiteralsFormat.values()) {
                for (boolean errors : new boolean[] {false, true}) {
                    for (boolean parameters : new boolean[] {true, false}) {
                        all.add(new Settings(literals, format, errors, parameters));
                    }
                }
            }
        }
        return all.stream();
    }

    /** A statement and its parameters, with the secret it must keep out of the logs. */
    record Statement(String text, Map<String, Object> parameters) {}

    /**
     * Statements that each carry {@code secret}: a mistyped {@code CREATE USER} with a password
     * literal, a syntax error in an {@code ALTER USER} whose password is a parameter, a {@code CREATE SECRET} with a
     * literal where Neo4j requires an external reference, and the {@code ALTER CURRENT USER SET PASSWORD} forms
     * (literals and parameters with a syntax error, and the well-formed statement refused for its wrong password).
     */
    static List<Statement> statementsCarrying(String secret) {
        String other = secret + "-new";
        return List.of(
                new Statement("CREATE USER withheld_new SET PASSWORD '" + secret + "' CHANGE NOT REQUIRD", Map.of()),
                new Statement("ALTER USER withheld_target SET PASSWORD $pw CHANGE NOT REQUIRD", Map.of("pw", secret)),
                new Statement(
                        "CYPHER 25 CREATE SECRET withheldSecret OF TYPE basic SET username 'alice' " + "SET password '"
                                + secret + "'",
                        Map.of()),
                new Statement(
                        "ALTER CURRENT USER SET PASSWORD FROM '" + secret + "' TO '" + other + "' CHANGE NOT REQUIRD",
                        Map.of()),
                new Statement(
                        "ALTER CURRENT USER SET PASSWORD FROM $old TO $new CHANGE NOT REQUIRD",
                        Map.of("old", secret, "new", other)),
                new Statement("ALTER CURRENT USER SET PASSWORD FROM '" + secret + "' TO '" + other + "'", Map.of()));
    }

    @ParameterizedTest
    @MethodSource("everyCombination")
    void noSecretOfAStatementThatDoesNotParseReachesAnyServerLog(Settings settings) throws Exception {
        String secret = "withheld-secret-" + UUID.randomUUID();
        settings.apply();
        try {
            for (Statement statement : statementsCarrying(secret)) {
                runOverBolt(statement);
                postToTheQueryApi(statement);
                postToTheTransactionalEndpoint(statement);
            }
            awaitSentinel();
        } finally {
            Settings.defaults().apply();
        }
        for (Path log : serverLogs()) {
            assertThat(Files.readString(log, StandardCharsets.UTF_8))
                    .as("%s under %s", log.getFileName(), settings)
                    .doesNotContain(secret);
        }
    }

    @Test
    void underDefaultSettingsTheEntryIsTheMarkerTheObfuscatedParametersAndTheStatusAndPosition() {
        String secret = "withheld-shape-" + UUID.randomUUID();
        String statement = "ALTER USER withheld_target SET PASSWORD $pw CHANGE NOT REQUIRD // shape";
        try (Session session = driver.session(SessionConfig.forDatabase("system"))) {
            assertThatThrownBy(() -> session.run(statement, Map.of("pw", secret, "other", 42))
                            .consume())
                    .as("the client still receives Neo4j's full error")
                    .isInstanceOf(Neo4jException.class)
                    .hasMessageContaining("REQUIRD");
        }
        awaitSentinel();

        List<String> entries = queryLog.entriesContaining(WITHHELD).stream()
                .filter(entry -> entry.contains("{other: '******', pw: '******'}")
                        || entry.contains("{pw: '******', other: '******'}"))
                .toList();
        assertThat(entries)
                .as("one failed-query entry with every parameter obfuscated")
                .hasSize(1);
        String entry = entries.get(0);
        assertThat(entry)
                .as("one line, no stack trace, the status and position last: %s", entry)
                .doesNotContain("\n")
                .contains(" ERROR id:")
                .contains(" - " + WITHHELD + " - {")
                .containsPattern(FAIL_CLOSED_REASON)
                .doesNotContain("REQUIRD")
                .doesNotContain(secret);
    }

    @Test
    void underDefaultSettingsAStatementThatParsesIsWrittenAsBefore() {
        String query = "UNWIND [0] AS zero RETURN 1 / zero AS parsedFailure";
        try (Session session = driver.session()) {
            session.run(query).consume();
        } catch (Neo4jException expected) {
            // Division by zero, raised at runtime once the statement has parsed.
        }
        String entry = queryLog.awaitEntryWhere(
                "the failed-query entry", candidate -> candidate.contains(" ERROR ") && candidate.contains(query));
        assertThat(entry)
                .as("the text, Neo4j's reason and a stack trace: %s", entry)
                .contains(" - " + query + " - {} - ")
                .contains("/ by zero")
                .contains("\n");
    }

    private static void runOverBolt(Statement statement) {
        try (Session session = driver.session(SessionConfig.forDatabase("system"))) {
            session.run(statement.text(), statement.parameters()).consume();
        } catch (Neo4jException expected) {
            // Every statement here is refused; the client still receives Neo4j's full error.
        }
    }

    private static void postToTheQueryApi(Statement statement) throws IOException, InterruptedException {
        post(
                "db/system/query/v2",
                "{\"statement\": " + json(statement.text()) + ", \"parameters\": " + json(statement.parameters())
                        + "}");
    }

    private static void postToTheTransactionalEndpoint(Statement statement) throws IOException, InterruptedException {
        post(
                "db/system/tx/commit",
                "{\"statements\": [{\"statement\": " + json(statement.text()) + ", \"parameters\": "
                        + json(statement.parameters()) + "}]}");
    }

    private static void post(String path, String body) throws IOException, InterruptedException {
        String credentials =
                Base64.getEncoder().encodeToString(("neo4j:" + ADMIN_PASSWORD).getBytes(StandardCharsets.UTF_8));
        http.send(
                HttpRequest.newBuilder(URI.create(neo4j.httpURI().toString() + path))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .header("Authorization", "Basic " + credentials)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.discarding());
    }

    private static String json(Map<String, Object> parameters) {
        StringBuilder object = new StringBuilder("{");
        parameters.forEach((name, value) -> {
            if (object.length() > 1) {
                object.append(", ");
            }
            object.append(json(name)).append(": ");
            object.append(value instanceof String text ? json(text) : String.valueOf(value));
        });
        return object.append('}').toString();
    }

    private static String json(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** A sentinel whose alias is its mark, since obfuscate_literals would obfuscate a literal one. */
    private static void awaitSentinel() {
        String alias = "sentinel_" + UUID.randomUUID().toString().replace("-", "");
        try (Session session = driver.session()) {
            session.run("RETURN 1 AS " + alias).consume();
        }
        queryLog.awaitEntryContaining(alias);
    }

    /** {@code query.log}, every security log file (plain and JSON), {@code debug.log}, {@code neo4j.log} and {@code http.log} in the logs directory, as present. */
    private static List<Path> serverLogs() throws IOException {
        Path logs = neo4j.config().get(GraphDatabaseSettings.logs_directory);
        try (Stream<Path> files = Files.list(logs)) {
            List<Path> selected = files.filter(Files::isRegularFile)
                    .filter(file -> {
                        String name = file.getFileName().toString();
                        return name.startsWith("query.")
                                || name.startsWith("security.")
                                || name.startsWith("debug.")
                                || name.startsWith("neo4j.")
                                || name.startsWith("http.");
                    })
                    .toList();
            assertThat(selected).as("the logs in %s", logs).contains(queryLog.path());
            return selected;
        }
    }
}
