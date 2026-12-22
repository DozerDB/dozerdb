/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.kernel.impl.database;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;

class AuthenticationEvidenceIntegrationTest {
    @Test
    void realNativeLoginsAndDenialsProduceAttributableSafeRecords(@TempDir Path home) throws Exception {
        var json = home.resolve("security.json");
        var text = home.resolve("security.log");
        var config = home.resolve("logs.xml");
        Files.writeString(
                config,
                """
            <Configuration status="ERROR"><Appenders>
              <File name="Text" fileName="%s"><PatternLayout pattern="%%m%%n"/></File>
              <File name="Json" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
            </Appenders><Loggers><Root level="OFF"/>
              <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Text"/><AppenderRef ref="Json"/></Logger>
            </Loggers></Configuration>
            """
                        .formatted(text, json));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config)
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
                session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'auth-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "auth-admin-canary-123"));
                    var session = admin.session(SessionConfig.forDatabase("system"))) {
                session.run("CREATE USER evidenceReader SET PASSWORD 'auth-reader-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                session.run("GRANT ROLE reader TO evidenceReader").consume();
            }
            try (var failed = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.basic("missing-user", "failed-auth-canary-123"))) {
                var error = assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, failed::verifyConnectivity);
                assertFalse(error.toString().contains("canary"));
            }
            try (var reader = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("evidenceReader", "auth-reader-canary-123"));
                    var graph = reader.session(SessionConfig.forDatabase("neo4j"))) {
                assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run("CREATE (:Denied)")
                        .consume());
            }
            WaitLimit.until(
                    "the denial of evidenceReader is in the security log", () -> Files.readAllLines(json).stream()
                            .anyMatch(
                                    line -> line.contains("AUTHORIZATION_DENIED") && line.contains("evidenceReader")));
            var records = Files.readAllLines(json).stream()
                    .map(line -> {
                        try {
                            return new com.fasterxml.jackson.databind.ObjectMapper().readTree(line);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                    })
                    .toList();
            var success = records.stream()
                    .filter(e -> e.path("dozerdb").path("action").asText().equals("AUTHENTICATION_SUCCESS")
                            && e.path("executingUser").asText().equals("evidenceReader"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("native", success.path("dozerdb").path("provider").asText());
            assertEquals("evidenceReader", success.path("authenticatedUser").asText());
            assertTrue(success.path("dozerdb").path("connectionId").asText().startsWith("bolt-"));
            assertNotEquals(
                    "unknown", success.path("dozerdb").path("principalId").asText());
            var failed = records.stream()
                    .filter(e -> e.path("dozerdb").path("action").asText().equals("AUTHENTICATION_FAILURE"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("unknown", failed.path("authenticatedUser").asText());
            assertEquals(
                    "missing-user", failed.path("dozerdb").path("attemptedUser").asText());
            var denied = records.stream()
                    .filter(e -> e.path("dozerdb").path("action").asText().equals("AUTHORIZATION_DENIED")
                            && e.path("executingUser").asText().equals("evidenceReader"))
                    .findFirst()
                    .orElseThrow();
            assertEquals("evidenceReader", denied.path("executingUser").asText());
            assertEquals("neo4j", denied.path("database").asText());
            assertTrue(Files.readString(text).contains("attemptedUser=missing-user"));
            assertTrue(Files.readString(text).contains("connectionId=bolt-"));
            assertTrue(Files.readString(text).contains("processId="));
            for (var path : List.of(text, json))
                assertFalse(Files.readString(path).contains("canary"));
        }
    }

    @Test
    void disablingSuccessfulLoginOutputKeepsDenialsAndDurablePolicyEvidence(@TempDir Path home) throws Exception {
        var json = home.resolve("security.json");
        var config = home.resolve("logs.xml");
        Files.writeString(
                config,
                """
            <Configuration status="ERROR"><Appenders>
              <File name="Json" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
            </Appenders><Loggers><Root level="OFF"/>
              <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Json"/></Logger>
            </Loggers></Configuration>
            """
                        .formatted(json));
        var setting = org.neo4j.configuration.SettingImpl.newBuilder(
                        "dbms.security.log_successful_authentication",
                        org.neo4j.configuration.SettingValueParsers.BOOL,
                        true)
                .build();
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(setting, false)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config)
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
                session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'suppressed-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "suppressed-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER noaccess SET PASSWORD 'noaccess-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("DENY ACCESS ON DATABASE neo4j TO PUBLIC").consume();
                // A committed policy change is in the security log before its statement returns.
                String id = null;
                for (String line : Files.readAllLines(json)) {
                    if (line.isBlank()) continue;
                    var change = new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(line)
                            .path("dozerdb");
                    if (change.has("changes") && change.has("policyRevision"))
                        id = change.path("eventId").asText();
                }
                assertNotNull(id, "The latest policy change is in the security log");
                assertFalse(id.isBlank());
                try (var denied = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("noaccess", "noaccess-canary-123"));
                        var graph = denied.session(SessionConfig.forDatabase("neo4j"))) {
                    assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> graph.run("RETURN 1")
                            .consume());
                }
                try (var denied =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.basic("absent", "bad-canary-123"))) {
                    assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, denied::verifyConnectivity);
                }
                String changeId = id;
                WaitLimit.until(
                        "the failed login and the denial are in the security log",
                        () -> Files.readString(json).contains(changeId)
                                && Files.readString(json).contains("AUTHORIZATION_DENIED"));
                String output = Files.readString(json);
                assertTrue(output.contains(id));
                assertTrue(output.contains("AUTHENTICATION_FAILURE"));
                assertTrue(output.contains("AUTHORIZATION_DENIED"));
                assertTrue(output.contains("noaccess"));
                assertFalse(output.contains("AUTHENTICATION_SUCCESS"));
                assertFalse(output.contains("canary"));
            }
        }
    }

    @Test
    void stalledAndFailingDeliveryHasBoundedGapsAndNeverGrantsDeniedWork(@TempDir Path home) throws Exception {
        var gate = new java.util.concurrent.CountDownLatch(1);
        var entered = new java.util.concurrent.CountDownLatch(1);
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean(true);
        var recorderError = new java.util.concurrent.atomic.AtomicBoolean();
        var attempts = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var appended = new java.util.concurrent.CopyOnWriteArrayList<java.util.Map<String, Object>>();
        var stalling = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.dozerdb.security.ProviderEvents.Sink sink = event -> {
            attempts.add((String) event.get("id"));
            // Only the first append stalls: the delivery thread's, so nothing leaves the queue. A denial that finds
            // the queue full is written by the thread that raised it, and a sink that stalled every caller would hold
            // the refused requests below instead of failing their lines.
            if (stalling.compareAndSet(true, false)) {
                entered.countDown();
                gate.await();
            }
            if (unavailable.get()) {
                if (recorderError.get()) throw new AssertionError("sink-error-canary-123");
                throw new java.io.IOException("sink-secret-canary-123");
            }
            appended.add(event);
        };
        var log = org.dozerdb.security.SecurityLogFile.in(home.resolve("logs"));
        try (var server = eventServer(sink)
                .withConfig(org.neo4j.configuration.DozerDbSettings.authentication_event_queue_capacity, 16)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
                session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'load-admin-canary-123'")
                        .consume();
            }
            assertTrue(entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
            // One connection: a second one the pool opened between the health snapshots below would log in, and its
            // authentication event would reach the full queue and count one more drop.
            try (var admin = GraphDatabase.driver(
                            server.boltURI(),
                            AuthTokens.basic("neo4j", "load-admin-canary-123"),
                            org.neo4j.driver.Config.builder()
                                    .withMaxConnectionPoolSize(1)
                                    .build());
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER loadreader SET PASSWORD 'load-reader-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO loadreader").consume();
                try (var reader = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("loadreader", "load-reader-canary-123"));
                        var graph = reader.session(SessionConfig.forDatabase("neo4j"));
                        var readSystem = reader.session(SessionConfig.forDatabase("system"))) {
                    assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> readSystem
                            .run("CALL dozerdb.security.authenticationHealth()")
                            .consume());
                    for (int i = 0; i < 80; i++)
                        assertThrows(
                                org.neo4j.driver.exceptions.Neo4jException.class,
                                () -> graph.run("CREATE (:ForbiddenByLoad)").consume());
                    assertEquals(
                            0,
                            graph.run("MATCH (n:ForbiddenByLoad) RETURN count(n) AS n")
                                    .single()
                                    .get("n")
                                    .asInt());
                }
                var health = system.run("CALL dozerdb.security.authenticationHealth()")
                        .single();
                assertEquals("DEGRADED", health.get("status").asString());
                assertTrue(health.get("queued").asLong() <= 16);
                assertEquals(1, health.get("inFlight").asLong());
                assertTrue(health.get("dropped").asLong() > 0);
                // The drops are lines this failing sink rejected from the threads that raised them, each counted as a
                // failed delivery too; the delivery thread itself has not failed yet.
                long rejected = health.get("deliveryFailures").asLong();
                assertTrue(rejected > 0 && rejected <= health.get("dropped").asLong(), health.toString());
                assertEquals(0, health.get("synchronous").asLong());
                assertEquals(0, health.get("appended").asLong());
                assertFalse(health.toString().contains("canary"));
                assertFalse(appended.size() > 0);
                gate.countDown();
                WaitLimit.until(
                        "the delivery thread's failure is counted",
                        () -> system.run("CALL dozerdb.security.authenticationHealth()")
                                        .single()
                                        .get("deliveryFailures")
                                        .asLong()
                                != rejected);
                unavailable.set(false);
                WaitLimit.until(
                        "the queued authentication events are delivered",
                        () -> system.run("CALL dozerdb.security.authenticationHealth()")
                                        .single()
                                        .get("queued")
                                        .asLong()
                                == 0);
                var recovered = system.run("CALL dozerdb.security.authenticationHealth()")
                        .single();
                assertTrue(recovered.get("deliveryFailures").asLong() > rejected);
                assertEquals(0, recovered.get("queued").asLong());
                assertTrue(recovered.get("appended").asLong() > 0);
                assertEquals(
                        "DEGRADED",
                        recovered.get("status").asString(),
                        "Historical gaps must remain visible after recovery");
                // No event was recorded between the snapshots, so recovery has no new event to drop.
                assertEquals(
                        health.get("observed").asLong(),
                        recovered.get("observed").asLong());
                assertEquals(
                        health.get("dropped").asLong(), recovered.get("dropped").asLong());
                assertTrue(java.util.Collections.frequency(attempts, attempts.get(0)) >= 2);
                assertEquals(
                        appended.size(),
                        appended.stream().map(e -> e.get("id")).distinct().count());
                assertTrue(appended.stream().anyMatch(e -> ((Number) e.get("droppedBeforeAppend")).longValue() > 0));
                assertFalse(appended.toString().contains("canary"));
                var policyActions = log.policyEvents().stream()
                        .map(event -> String.valueOf(event.get("action")))
                        .toList();
                for (String action : List.of("CREATE_USER", "GRANT_ROLE"))
                    assertTrue(
                            policyActions.stream().anyMatch(logged -> logged.contains(action)),
                            "Policy changes reach the security log whatever the authentication event delivery does: "
                                    + policyActions);
                for (int cycle = 0; cycle < 3; cycle++) {
                    recorderError.set(cycle == 2);
                    unavailable.set(true);
                    try (var bad = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("absent" + cycle, "repeat-canary-123"))) {
                        assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, bad::verifyConnectivity);
                    }
                    long before = system.run("CALL dozerdb.security.authenticationHealth()")
                            .single()
                            .get("deliveryFailures")
                            .asLong();
                    WaitLimit.until(
                            "a further delivery failure is counted",
                            () -> system.run("CALL dozerdb.security.authenticationHealth()")
                                            .single()
                                            .get("deliveryFailures")
                                            .asLong()
                                    > before);
                    assertTrue(
                            system.run("CALL dozerdb.security.authenticationHealth()")
                                            .single()
                                            .get("deliveryFailures")
                                            .asLong()
                                    > before,
                            "Every failure cycle remains observable, including recorder Errors");
                    unavailable.set(false);
                    WaitLimit.until(
                            "no authentication event is in flight",
                            () -> system.run("CALL dozerdb.security.authenticationHealth()")
                                            .single()
                                            .get("inFlight")
                                            .asLong()
                                    == 0);
                }
            }
        } finally {
            gate.countDown();
        }
    }

    private static org.neo4j.harness.Neo4jBuilder eventServer(org.dozerdb.security.ProviderEvents.Sink sink) {
        return new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
            @Override
            protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                    org.neo4j.configuration.Config config, org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                var extra = new org.neo4j.collection.Dependencies();
                extra.satisfyDependency(sink);
                return super.createNeo(
                        config,
                        org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                .dependencies(extra));
            }
        }.withDisabledServer().withConfig(GraphDatabaseSettings.auth_enabled, true);
    }

    @Test
    void malformedTokensAndHostileNamesStayBoundedAcrossRotationAndDiagnostics(
            @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path home) throws Exception {
        var json = home.resolve("security.json");
        var config = home.resolve("logs.xml");
        var debug = home.resolve("debug.log");
        Files.writeString(
                config,
                """
          <Configuration status="ERROR"><Appenders>
            <RollingFile name="Security" fileName="%s" filePattern="%s/security-%%i.json"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/><Policies><SizeBasedTriggeringPolicy size="8 KB"/></Policies><DefaultRolloverStrategy max="3"/></RollingFile>
            <File name="Debug" fileName="%s"><PatternLayout pattern="%%m%%n"/></File>
          </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="Debug"/></Root>
            <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Security"/></Logger>
          </Loggers></Configuration>
          """
                        .formatted(json, home, debug));
        String hostile = "attacker\nforged\r\u0085\u2028\u2029\u202e[admin]" + "x".repeat(5000) + "TRUNCATED_TAIL";
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(org.neo4j.configuration.connectors.BoltConnectorInternalSettings.protocol_logging, true)
                .withConfig(
                        org.neo4j.configuration.connectors.BoltConnectorInternalSettings.protocol_logging_mode,
                        org.neo4j.configuration.connectors.BoltConnectorInternalSettings.ProtocolLoggingMode.BOTH)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config)
                .build()) {
            for (int i = 0; i < 35; i++) {
                var token = i % 2 == 0
                        ? AuthTokens.basic(hostile, "hostile-password-canary-123")
                        : AuthTokens.custom(
                                "unknown",
                                "jwt-secret-canary-123",
                                "native",
                                "scheme-secret-canary-123",
                                java.util.Map.of("client_secret", "client-secret-canary-123"));
                try (var denied = GraphDatabase.driver(server.boltURI(), token)) {
                    var failure =
                            assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, denied::verifyConnectivity);
                    for (Throwable cause = failure; cause != null; cause = cause.getCause())
                        assertFalse(cause.toString().contains("canary"));
                }
            }
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'rotation-admin-canary-123'")
                        .consume();
            }
            try (var admin = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("neo4j", "rotation-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                var settled = new org.neo4j.driver.Record[1];
                WaitLimit.until("no authentication event is queued or in flight", () -> {
                    settled[0] = system.run("CALL dozerdb.security.authenticationHealth()")
                            .single();
                    return settled[0].get("queued").asLong() == 0
                            && settled[0].get("inFlight").asLong() == 0;
                });
                var health = settled[0];
                assertEquals(0, health.get("dropped").asLong());
                assertTrue(health.get("appended").asLong() >= 37);
                var exported = new java.io.ByteArrayOutputStream();
                server.printLogs(new java.io.PrintStream(exported));
                assertFalse(exported.toString(java.nio.charset.StandardCharsets.UTF_8)
                        .contains("canary"));
            }
            try (var paths = Files.list(home)) {
                var security = paths.filter(
                                path -> path.getFileName().toString().startsWith("security"))
                        .toList();
                assertTrue(security.size() >= 2, "Rotation must actually occur");
                assertTrue(security.size() <= 4, "Retention remains at current plus three archives");
                boolean sawHostile = false;
                for (var file : security) {
                    assertTrue(Files.size(file) < 14000, "One bounded record may cross the 8 KB rollover threshold");
                    for (String line : Files.readAllLines(file)) {
                        var event = new com.fasterxml.jackson.databind.ObjectMapper().readTree(line);
                        assertEquals("security", event.path("type").asText());
                        assertFalse(line.contains("canary"));
                        assertFalse(line.contains("TRUNCATED_TAIL"));
                        assertFalse(line.contains("\u0085"));
                        assertFalse(line.contains("\u202e"));
                        String attempted =
                                event.path("dozerdb").path("attemptedUser").asText();
                        if (attempted.startsWith("attacker")) {
                            sawHostile = true;
                            assertTrue(attempted.contains("\\u000a"));
                            assertTrue(attempted.length() < 1600);
                            assertEquals(
                                    "unknown", event.path("authenticatedUser").asText());
                        }
                    }
                }
                assertTrue(sawHostile);
            }
            var debugText = Files.readString(debug);
            assertTrue(debugText.contains("LogonMessage[contents omitted]"));
            assertTrue(debugText.contains("RunMessage[contents omitted]"));
            assertTrue(debugText.contains("Blob ("));
            assertFalse(debugText.contains("|00000000|"), "No encoded protocol payload in diagnostics");
            for (String category :
                    List.of("hostile-password", "jwt-secret", "scheme-secret", "client-secret", "rotation-admin")) {
                if (debugText.contains(category + "-canary-123"))
                    System.err.println("Secret canary category " + category + " found in retained fixture " + debug);
                assertFalse(debugText.contains(category + "-canary-123"), category);
            }
        }
    }

    @Test
    void nativeHttpAuthenticationAndDenialKeepHeadersOutOfDiagnostics(
            @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path home) throws Exception {
        var json = home.resolve("security.json");
        var debug = home.resolve("debug.log");
        var config = home.resolve("logs.xml");
        Files.writeString(
                config,
                """
          <Configuration status="ERROR"><Appenders>
            <File name="Security" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
            <File name="Debug" fileName="%s"><PatternLayout pattern="%%c %%m%%n"/></File>
          </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="Debug"/></Root>
            <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Security"/></Logger>
          </Loggers></Configuration>
          """
                        .formatted(json, debug));
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, config)
                .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'http-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "http-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER httpreader SET PASSWORD 'http-reader-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO httpreader").consume();
            }
            // Java 17's HttpClient is not closeable.
            var client = java.net.http.HttpClient.newHttpClient();
            {
                String good = java.util.Base64.getEncoder()
                        .encodeToString(
                                "httpreader:http-reader-canary-123".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String bad = java.util.Base64.getEncoder()
                        .encodeToString(
                                "httpreader:http-failed-canary-123".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var read = http(client, server.httpURI(), good, "RETURN 7 AS value");
                assertEquals(200, read.statusCode(), read.body());
                assertTrue(read.body().contains("7"));
                var denied = http(client, server.httpURI(), good, "CREATE (:HttpForbidden)");
                assertTrue(denied.body().contains("Security.Forbidden"), denied.body());
                var failed = http(client, server.httpURI(), bad, "RETURN 7");
                assertEquals(401, failed.statusCode());
                for (var response : List.of(read, denied, failed))
                    assertFalse(response.body().contains("canary"));
                WaitLimit.until("the failed authentication is in the security log", () -> Files.readString(json)
                        .contains("AUTHENTICATION_FAILURE"));
                var records = Files.readAllLines(json).stream()
                        .map(line -> {
                            try {
                                return new com.fasterxml.jackson.databind.ObjectMapper().readTree(line);
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                        })
                        .toList();
                assertTrue(records.stream()
                        .anyMatch(e -> e.path("source").asText().startsWith("http:")
                                && e.path("dozerdb").path("action").asText().equals("AUTHENTICATION_SUCCESS")
                                && e.path("executingUser").asText().equals("httpreader")));
                assertTrue(records.stream()
                        .anyMatch(e -> e.path("source").asText().startsWith("http:")
                                && e.path("dozerdb").path("action").asText().equals("AUTHORIZATION_DENIED")));
                var debugText = Files.readString(debug);
                for (String secret : List.of(
                        "http-admin-canary-123", "http-reader-canary-123", "http-failed-canary-123", good, bad)) {
                    if (debugText.contains(secret)) System.err.println("HTTP canary retained in " + debug);
                    assertFalse(debugText.contains(secret), "HTTP secret in diagnostics");
                }
                assertFalse(Files.readString(json).contains("canary"));
            }
        }
    }

    private static java.net.http.HttpResponse<String> http(
            java.net.http.HttpClient client, java.net.URI base, String basic, String statement) throws Exception {
        String body = new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(java.util.Map.of("statements", List.of(java.util.Map.of("statement", statement))));
        return client.send(
                java.net.http.HttpRequest.newBuilder(base.resolve("db/neo4j/tx/commit"))
                        .header("Authorization", "Basic " + basic)
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rejectedProviderContextsNeverAttributeAnUnverifiedPrincipalAndClearCredentials() throws Exception {
        var delivered = new java.util.concurrent.CopyOnWriteArrayList<java.util.Map<String, Object>>();
        try (var server = eventServer(delivered::add).build()) {
            var resolver = ((org.neo4j.kernel.internal.GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver();
            var manager = resolver.resolveDependency(org.neo4j.kernel.api.security.AuthManager.class);
            byte[] password = "provider-password-canary-123".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var token = org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken("neo4j", password);
            var rejected = manager.login(
                    token, org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION);
            assertEquals(
                    org.neo4j.internal.kernel.api.security.AuthenticationResult.FAILURE,
                    rejected.subject().getAuthenticationResult());
            assertEquals(
                    "",
                    rejected.subject().authenticatedUser(),
                    "A failed password cannot establish authenticated provenance");
            assertArrayEquals(new byte[password.length], password);
            var database = new org.neo4j.kernel.database.PrivilegeDatabaseReference() {
                public String name() {
                    return "neo4j";
                }

                public String owningDatabaseName() {
                    return "neo4j";
                }

                public boolean isShard() {
                    return false;
                }
            };
            assertThrows(
                    org.neo4j.graphdb.security.AuthorizationViolationException.class,
                    () -> rejected.authorize(
                            null,
                            database,
                            resolver.resolveDependency(
                                    org.neo4j.internal.kernel.api.security.AbstractSecurityLog.class)));
            var malformed = new java.util.HashMap<String, Object>();
            byte[] credential = "provider-token-canary-123".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            malformed.put("scheme", "provider-scheme-canary-123");
            malformed.put("principal", "neo4j");
            malformed.put("credentials", credential);
            var error = assertThrows(
                    org.neo4j.kernel.api.security.exception.InvalidAuthTokenException.class,
                    () -> manager.login(
                            malformed,
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION));
            for (Throwable cause = error; cause != null; cause = cause.getCause())
                assertFalse(cause.toString().contains("canary"));
            assertArrayEquals(new byte[credential.length], credential);
            var events = resolver.resolveDependency(org.dozerdb.security.ProviderEvents.class);
            events.record(
                    org.dozerdb.security.ProviderEvents.Action.TRUST_FAILURE,
                    org.dozerdb.security.ProviderEvents.Reason.PROVIDER_UNAVAILABLE,
                    "external-provider",
                    null,
                    null,
                    null);
            WaitLimit.until("four events are delivered", () -> delivered.size() >= 4, delivered::toString);
            assertEquals(4, delivered.size());
            assertTrue(delivered.stream()
                    .allMatch(e -> e.get("authenticatedUser").equals("unknown")
                            && e.get("principalId").equals("unknown")));
            assertTrue(delivered.stream()
                    .anyMatch(e -> e.get("action").equals("TRUST_FAILURE")
                            && e.get("provider").equals("external-provider")));
            assertFalse(delivered.toString().contains("canary"));
            // Controlled real-kernel fault: required native policy is unavailable before credential verification.
            org.dozerdb.security.PolicyStoreFault.inject(server.databaseManagementService(), node -> node.delete());
            byte[] unavailablePassword =
                    "unavailable-password-canary-123".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var unavailableToken =
                    org.neo4j.kernel.api.security.AuthToken.newBasicAuthToken("neo4j", unavailablePassword);
            var unavailableError = assertThrows(
                    org.neo4j.graphdb.security.AuthProviderFailedException.class,
                    () -> manager.login(
                            unavailableToken,
                            org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo.EMBEDDED_CONNECTION));
            assertNull(unavailableError.getCause());
            assertArrayEquals(new byte[unavailablePassword.length], unavailablePassword);
            WaitLimit.until("the fifth event is delivered", () -> delivered.size() >= 5, delivered::toString);
            assertEquals("TRUST_FAILURE", delivered.get(delivered.size() - 1).get("action"));
            assertEquals(
                    "PROVIDER_UNAVAILABLE", delivered.get(delivered.size() - 1).get("reason"));
            assertFalse(delivered.toString().contains("canary"));
        }
    }
}
