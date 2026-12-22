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

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;

/** Authentication credentials must not become query data, including with early raw query logging selected. */
class AuthenticationRedactionIT {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authenticationSecretsStayOutsideQueryLogsAndDiagnostics(boolean earlyRaw) throws Exception {
        try (var server = QueryLogServers.startWithBolt(
                builder -> builder.withConfig(GraphDatabaseSettings.auth_enabled, true))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'interaction-admin-canary-123'")
                        .consume();
            }
            // Raw query text is intentionally outside the credential-redaction guarantee. Only authentication
            // credentials are sent after selecting raw mode; credential administration above used safe defaults.
            QueryLogServers.setDynamic(server, GraphDatabaseSettings.log_queries_early_raw_logging_enabled, earlyRaw);
            for (var token : List.of(
                    AuthTokens.basic("absent", "interaction-password-canary-123"),
                    AuthTokens.custom(
                            "absent",
                            "interaction-token-canary-123",
                            "native",
                            "interaction-scheme-canary-123",
                            java.util.Map.of("client_secret", "interaction-client-canary-123")))) {
                try (var driver = GraphDatabase.driver(server.boltURI(), token)) {
                    var failure =
                            assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, driver::verifyConnectivity);
                    for (Throwable cause = failure; cause != null; cause = cause.getCause())
                        assertFalse(cause.toString().contains("canary"));
                }
            }
            var queryLog = QueryLogFile.of(server);
            String sentinel = QueryLogFile.sentinelQuery();
            try (var admin = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("neo4j", "interaction-admin-canary-123"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run(sentinel).consume();
            }
            queryLog.awaitEntryContaining(sentinel);
            var logs = server.config().get(GraphDatabaseSettings.logs_directory);
            try (var files = Files.walk(logs)) {
                for (var file : files.filter(Files::isRegularFile).toList())
                    assertFalse(
                            Files.readString(file).contains("canary"),
                            file.getFileName().toString());
            }
            var exported = new java.io.ByteArrayOutputStream();
            server.printLogs(new java.io.PrintStream(exported));
            assertFalse(
                    exported.toString(java.nio.charset.StandardCharsets.UTF_8).contains("canary"));
        }
    }
}
