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

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4jBuilder;

/** Native logins through the provider dispatch: one event, native attribution, native's own diagnostics. */
class NativeDispatchIntegrationTest {
    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";

    @Test
    void malformedNativeLoginIsRecordedOnceAndAttributedToNativeOnANativeOnlyServer(@TempDir Path home)
            throws Exception {
        malformedNativeLoginIsRecordedOnce(home, nativeOnly());
    }

    @Test
    void malformedNativeLoginIsRecordedOnceAndAttributedToNativeBesideAnOidcProvider(@TempDir Path home)
            throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home)) {
            malformedNativeLoginIsRecordedOnce(home, OidcAdmissionIntegrationTest.configured(provider));
        }
    }

    @Test
    void nativeOutageIsRecordedOnceWithNativeDiagnosticOnANativeOnlyServer(@TempDir Path home) throws Exception {
        nativeOutageIsRecordedOnce(home, nativeOnly());
    }

    @Test
    void nativeOutageIsRecordedOnceWithNativeDiagnosticBesideAnOidcProvider(@TempDir Path home) throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home)) {
            nativeOutageIsRecordedOnce(home, OidcAdmissionIntegrationTest.configured(provider));
        }
    }

    @Test
    void nativeOnlyServerRefusesAForeignRealmOrSchemeWithoutNamingAnUnconfiguredProviderKind(@TempDir Path home)
            throws Exception {
        var log = home.resolve("events.json");
        try (var server = logging(nativeOnly(), home, log).build()) {
            // Positive controls: the empty realm and the native realm both reach native authentication.
            for (var admitted :
                    List.of(AuthTokens.basic("neo4j", "neo4j"), AuthTokens.basic("neo4j", "neo4j", "native"))) {
                try (var client = GraphDatabase.driver(server.boltURI(), admitted)) {
                    client.verifyConnectivity();
                }
            }
            var refusals = new java.util.LinkedHashMap<String, AuthToken>();
            refusals.put("basic with a foreign realm", AuthTokens.basic("neo4j", "neo4j", "corporate-directory"));
            refusals.put("bearer", AuthTokens.bearer("native-only-bearer-canary-123"));
            refusals.put(
                    "bearer with a provider realm",
                    AuthTokens.custom("", "native-only-bearer-canary-123", "oidc-fixture", "bearer", Map.of()));
            for (var entry : refusals.entrySet()) {
                try (var client = GraphDatabase.driver(server.boltURI(), entry.getValue())) {
                    var refused = assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey());
                    assertEquals(UNAUTHORIZED, refused.code(), entry.getKey());
                    String message = String.valueOf(refused.getMessage());
                    for (var absent : List.of("oidc", "bearer access-token", "canary"))
                        assertFalse(
                                message.toLowerCase(java.util.Locale.ROOT).contains(absent),
                                entry.getKey() + " mentions " + absent + ": " + message);
                }
            }
            var failures = settled(log, "AUTHENTICATION_FAILURE", refusals.size());
            assertEquals(refusals.size(), failures.size(), attribution(failures));
            assertFalse(Files.readString(log).contains("canary"));
        }
    }

    private static void malformedNativeLoginIsRecordedOnce(Path home, Neo4jBuilder builder) throws Exception {
        var log = home.resolve("events.json");
        try (var server = logging(builder, home, log).build()) {
            // A Basic token whose credentials field is absent: native refuses the token's shape.
            var malformed = new org.neo4j.driver.internal.security.InternalAuthToken(
                    Map.of("scheme", Values.value("basic"), "principal", Values.value("neo4j")));
            try (var client = GraphDatabase.driver(server.boltURI(), malformed)) {
                var refused = assertThrows(Neo4jException.class, client::verifyConnectivity);
                assertEquals(UNAUTHORIZED, refused.code());
                assertTrue(
                        String.valueOf(refused.getMessage()).contains("invalid authentication fields"),
                        refused.getMessage());
            }
            var failures = settled(log, "AUTHENTICATION_FAILURE", 1);
            assertEquals(1, failures.size(), attribution(failures));
            assertEquals(
                    "native", failures.get(0).path("dozerdb").path("provider").asText());
            assertEquals(
                    "INVALID_TOKEN",
                    failures.get(0).path("dozerdb").path("reason").asText());
            assertEquals(List.of(), settled(log, "TRUST_FAILURE", 0));
        }
    }

    private static void nativeOutageIsRecordedOnce(Path home, Neo4jBuilder builder) throws Exception {
        var log = home.resolve("events.json");
        try (var server = logging(builder, home, log).build()) {
            // Controlled real-kernel fault: the required native policy is missing before credential verification.
            PolicyStoreFault.inject(server.databaseManagementService(), node -> node.delete());
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"))) {
                var refused = assertThrows(Neo4jException.class, client::verifyConnectivity);
                assertEquals("Neo.TransientError.Security.AuthProviderFailed", refused.code());
                // The client sees the generic outage text of either provider and nothing about OIDC.
                assertEquals("Authentication could not be completed; inspect security evidence.", refused.getMessage());
                for (Throwable cause = refused; cause != null; cause = cause.getCause())
                    assertFalse(cause.toString().contains("OIDC"), "outage diagnostic names OIDC");
            }
            var outages = settled(log, "TRUST_FAILURE", 1);
            assertEquals(1, outages.size(), attribution(outages));
            assertEquals(
                    "native", outages.get(0).path("dozerdb").path("provider").asText());
            assertEquals(
                    "PROVIDER_UNAVAILABLE",
                    outages.get(0).path("dozerdb").path("reason").asText());
        }
    }

    private static String attribution(List<JsonNode> events) {
        return events.stream()
                .map(event -> event.path("dozerdb").path("provider").asText() + "/"
                        + event.path("dozerdb").path("reason").asText())
                .toList()
                .toString();
    }

    private static Neo4jBuilder nativeOnly() {
        return DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true);
    }

    static Neo4jBuilder logging(Neo4jBuilder builder, Path home, Path log) throws Exception {
        var xml = home.resolve("logging.xml");
        Files.writeString(
                xml,
                """
            <Configuration status="ERROR"><Appenders><File name="Events" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File></Appenders><Loggers><Root level="OFF"/><Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Events"/></Logger></Loggers></Configuration>
            """
                        .formatted(log));
        return builder.withConfig(GraphDatabaseSettings.server_logging_config_path, xml);
    }

    /** Events of one action once at least {@code expected} have arrived and delivery has been quiet for a while. */
    static List<JsonNode> settled(Path log, String action, int expected) throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        long deadline = WaitLimit.deadline();
        List<JsonNode> matched = List.of();
        int quiet = 0;
        while (System.nanoTime() < deadline && quiet < 20) {
            var current = new java.util.ArrayList<JsonNode>();
            if (Files.exists(log))
                for (var line : Files.readAllLines(log)) {
                    if (line.isBlank()) continue;
                    var node = mapper.readTree(line);
                    if (node.path("dozerdb").path("action").asText().equals(action)) current.add(node);
                }
            quiet = current.size() >= expected && current.size() == matched.size() ? quiet + 1 : 0;
            matched = current;
            Thread.sleep(50);
        }
        return matched;
    }
}
