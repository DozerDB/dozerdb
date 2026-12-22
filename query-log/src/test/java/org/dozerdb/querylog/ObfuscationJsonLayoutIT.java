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

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.harness.Neo4j;

/**
 * Under the JSON layout, {@code db.logs.query.parameter_logging_enabled=false} leaves the {@code queryParameters} key
 * out of both the start and the end entry, and {@code db.logs.query.obfuscate_errors=true} writes the failed-query
 * entry with the obfuscated status description as its {@code failureReason} and throughout its {@code errorInfo} tree
 * (no message text) and with no {@code stacktrace}. The logging configuration is the same minimal file as
 * {@link JsonLayoutIT}'s.
 */
class ObfuscationJsonLayoutIT {

    private static Path home;
    private static Neo4j neo4j;
    private static Driver driver;
    private static QueryLogFile queryLog;

    @BeforeAll
    static void startServerWithTheJsonLayout() throws IOException {
        home = Files.createTempDirectory("dozerdb-query-log-json-obfuscation");
        Path xml = home.resolve("server-logs.xml");
        Files.writeString(xml, JsonLayoutIT.minimalServerLogsXml(), StandardCharsets.UTF_8);
        neo4j = QueryLogServers.startWithBolt(
                builder -> builder.withConfig(GraphDatabaseSettings.neo4j_home, home.toAbsolutePath())
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml.toAbsolutePath()));
        driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none());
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

    @Test
    void withParameterLoggingOffNeitherEntryHasTheQueryParametersKey() {
        String query = "MATCH (p:Person {name: $name}) RETURN p.born + $n // json, no parameters";
        Map<String, Object> parameters = Map.of("name", "Alexander the Great", "n", 42);
        QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_parameter_logging_enabled, false);
        try {
            run(query, parameters);
            JsonNode end = queryLog.awaitJsonEntryWhere("the end entry", entry -> isEntryOf(entry, "success", query));
            JsonNode start = queryLog.awaitJsonEntryWhere("the start entry", entry -> isEntryOf(entry, "start", query));
            assertThat(end.has("queryParameters")).as("%s", end).isFalse();
            assertThat(start.has("queryParameters")).as("%s", start).isFalse();
            assertThat(end.toString()).doesNotContain("Alexander");
        } finally {
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_parameter_logging_enabled, true);
        }
        String shown = "MATCH (p:Person {name: $name}) RETURN p.born + $n // json, parameters again";
        run(shown, parameters);
        JsonNode end = queryLog.awaitJsonEntryWhere("the end entry", entry -> isEntryOf(entry, "success", shown));
        assertThat(end.get("queryParameters").asText()).isEqualTo("{name: 'Alexander the Great', n: 42}");
    }

    @Test
    void underObfuscateErrorsTheFailedEntryCarriesTheObfuscatedDescriptionsAndNoStackTrace() {
        // A statement that parses and fails while running, so obfuscate_errors decides its failure part.
        String query = "UNWIND [0] AS zero RETURN 1 / zero AS obfuscatedJsonFailure";
        QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_errors, true);
        try {
            try (Session session = driver.session()) {
                assertThatThrownBy(() -> session.run(query).consume()).isInstanceOf(ClientException.class);
            }
            JsonNode entry = queryLog.awaitJsonEntryWhere("the failed entry", e -> isEntryOf(e, "fail", query));

            assertThat(entry.get("level").asText()).isEqualTo("ERROR");
            assertThat(entry.has("stacktrace")).as("no stack trace: %s", entry).isFalse();
            JsonNode errorInfo = entry.get("errorInfo");
            assertThat(entry.get("failureReason").asText())
                    .as("the obfuscated description stands in for the message: %s", entry)
                    .startsWith("error: ")
                    .isEqualTo(errorInfo.get("statusDescription").asText());
        } finally {
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_errors, false);
        }
    }

    /**
     * A statement refused in semantic analysis has no obfuscated view, so its entry fails closed whatever
     * {@code obfuscate_errors} says: the standard description of each code, even where Neo4j's obfuscated description
     * would keep a variable name it marks non-sensitive, and the code and position as the reason.
     */
    @Test
    void aStatementRefusedInSemanticAnalysisFailsClosedWithOrWithoutObfuscateErrors() {
        for (boolean obfuscateErrors : new boolean[] {false, true}) {
            String tag = "refused_" + UUID.randomUUID().toString().replace("-", "");
            String query = "MATCH (n) RETURN obfuscatedJsonVariable";
            QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_errors, obfuscateErrors);
            try {
                try (Session session = driver.session()) {
                    assertThatThrownBy(() -> session.run(query, Map.of(tag, 1)).consume())
                            .isInstanceOf(ClientException.class);
                }
                JsonNode entry = queryLog.awaitJsonEntryWhere(
                        "the failed entry",
                        e -> e.path("event").asText().equals("fail")
                                && e.path("queryParameters").asText().contains(tag));

                assertThat(entry.get("query").asText()).isEqualTo(WithheldEntryIT.WITHHELD);
                assertThat(entry.get("queryParameters").asText()).isEqualTo("{" + tag + ": '******'}");
                assertThat(entry.has("stacktrace"))
                        .as("no stack trace: %s", entry)
                        .isFalse();
                assertThat(entry.toString())
                        .as("under obfuscate_errors=%s nothing names the variable: %s", obfuscateErrors, entry)
                        .doesNotContain("obfuscatedJsonVariable");
                String code = entry.get("errorInfo").get("GQLSTATUS").asText();
                assertThat(entry.get("failureReason").asText()).startsWith(code + ": error: ");
            } finally {
                QueryLogServers.setDynamic(neo4j, GraphDatabaseSettings.log_queries_obfuscate_errors, false);
            }
        }
    }

    private static boolean isEntryOf(JsonNode entry, String event, String query) {
        return entry.path("event").asText().equals(event)
                && entry.path("query").asText().equals(query);
    }

    private static void run(String query, Map<String, Object> parameters) {
        try (Session session = driver.session()) {
            session.run(query, parameters).consume();
        }
    }
}
