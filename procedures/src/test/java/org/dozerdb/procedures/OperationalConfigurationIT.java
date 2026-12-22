/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.dozerdb.procedures;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.*;
import java.util.*;
import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.driver.*;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

class OperationalConfigurationIT {
    /**
     * The checks DozerDB owns run before the effect: an unknown or a non-dynamic setting is refused with a
     * diagnostic that names the setting, never the value, and the refusal is written to the security log.
     */
    @Test
    void trustedConfigurationPrevalidationRetainsSafeDiagnosticsAndRefusedOutcomes(@TempDir Path home)
            throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var server = ProcedureServers.start(builder -> builder.withConfig(BoltConnector.enabled, true)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .withConfig(GraphDatabaseSettings.data_directory, home))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            var config = ((GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveDependency(Config.class);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var graph = admin.session()) {
                for (var request : List.of(
                        List.of("dbms.security.auth_enabled", "false", "not dynamic"),
                        List.of("dbms.security.authentication_event_queue_capacity", "32", "not dynamic"),
                        List.of("dozerdb.unknown.setting", "refused-value-canary", "Unknown setting"))) {
                    var failure = assertThrows(Exception.class, () -> graph.run(
                                    "CALL dbms.setConfigValue($setting,$value)",
                                    Map.of("setting", request.get(0), "value", request.get(1)))
                            .consume());
                    assertTrue(failure.getMessage().contains(request.get(2)), failure.getMessage());
                    assertFalse(failure.getMessage().contains("effects may have occurred"), failure.getMessage());
                    assertFalse(failure.getMessage().contains("refused-value-canary"), failure.getMessage());
                }
                assertTrue(config.get(GraphDatabaseSettings.auth_enabled));
                var evidence = log.actionEvents().stream()
                        .filter(event -> "dbms.setConfigValue".equals(event.get("action")))
                        .toList();
                assertEquals(3, evidence.size(), evidence.toString());
                assertTrue(
                        evidence.stream().allMatch(event -> "REFUSED".equals(event.get("outcome"))),
                        evidence.toString());
                assertTrue(
                        evidence.stream().anyMatch(event -> "setting:unknown".equals(event.get("resource"))),
                        "An undeclared name is client input and is not logged");
                assertFalse((evidence + log.text()).contains("canary"));
                assertEquals(1, graph.run("RETURN 1 AS n").single().get("n").asInt());
            }
        }
    }

    /**
     * The hardened profile refuses, before the effect and with a recorded outcome, every runtime change or reset of
     * a TLS policy setting and of early raw query logging, and can not itself be switched off at runtime.
     */
    @Test
    void hardenedProfileRefusesTlsPolicyAndEarlyRawQueryLoggingChangesAtRuntime(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        var policy =
                org.neo4j.configuration.ssl.SslPolicyConfig.forScope(org.neo4j.configuration.ssl.SslPolicyScope.BOLT);
        try (var server = ProcedureServers.start(builder -> builder.withConfig(BoltConnector.enabled, true)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.data_directory, home)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .withConfig(policy.trust_expired, false))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            var config = ((GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveDependency(Config.class);
            // Deterministic real-kernel supplement: transport startup and TLS are proved by the packaged check.
            config.set(org.neo4j.configuration.DozerDbSettings.security_hardened, true);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var graph = admin.session()) {
                for (var request : List.of(
                        List.of("dbms.ssl.policy.bolt.trust_all", "true", "hardened"),
                        List.of("dbms.ssl.policy.bolt.trust_expired", "", "hardened"),
                        // Early raw query logging writes passwords before parsing: refused at runtime too.
                        List.of("db.logs.query.early_raw_logging_enabled", "true", "hardened"),
                        List.of("dbms.security.hardened", "false", "not dynamic"))) {
                    var failure = assertThrows(Exception.class, () -> graph.run(
                                    "CALL dbms.setConfigValue($setting,$value)",
                                    Map.of("setting", request.get(0), "value", request.get(1)))
                            .consume());
                    assertTrue(failure.getMessage().contains(request.get(2)), failure.getMessage());
                    assertFalse(failure.getMessage().contains("effects may have occurred"), failure.getMessage());
                }
                assertTrue(config.get(org.neo4j.configuration.DozerDbSettings.security_hardened));
                assertFalse(config.get(policy.trust_all));
                assertFalse(config.get(policy.trust_expired));
                assertFalse(config.get(GraphDatabaseSettings.log_queries_early_raw_logging_enabled));
                // Each refusal is one WARN line of the security log, naming the setting and never its value.
                var evidence = log.actionEvents().stream()
                        .filter(event -> "dbms.setConfigValue".equals(event.get("action")))
                        .toList();
                assertEquals(4, evidence.size(), evidence.toString());
                assertTrue(
                        evidence.stream().allMatch(event -> "REFUSED".equals(event.get("outcome"))),
                        evidence.toString());
                assertEquals(
                        List.of("HARDENED_TLS", "HARDENED_TLS", "HARDENED_RAW_LOGGING", "NOT_DYNAMIC"),
                        evidence.stream().map(event -> event.get("reason")).toList());
                assertEquals(
                        List.of(
                                "setting:dbms.ssl.policy.bolt.trust_all",
                                "setting:dbms.ssl.policy.bolt.trust_expired",
                                "setting:db.logs.query.early_raw_logging_enabled",
                                "setting:dbms.security.hardened"),
                        evidence.stream().map(event -> event.get("resource")).toList());
                assertTrue(
                        evidence.stream().allMatch(event -> "neo4j".equals(event.get("authenticatedUser"))),
                        evidence.toString());
                var lines = log.matching("action=dbms.setConfigValue", "outcome=REFUSED");
                assertEquals(4, lines.size(), log.text());
                assertTrue(lines.stream().allMatch(line -> line.startsWith("WARN")), lines.toString());
                assertEquals(1, graph.run("RETURN 1 AS n").single().get("n").asInt());
            }
        }
    }

    @Test
    void earlyRawQueryLoggingStaysChangeableAtRuntimeOutsideTheHardenedProfile(@TempDir Path home) {
        try (var server = ProcedureServers.start(builder -> builder.withConfig(BoltConnector.enabled, true)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.data_directory, home))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            var config = ((GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveDependency(Config.class);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var graph = admin.session()) {
                assertFalse(config.get(org.neo4j.configuration.DozerDbSettings.security_hardened));
                graph.run("CALL dbms.setConfigValue('db.logs.query.early_raw_logging_enabled', 'true')")
                        .consume();
                assertTrue(config.get(GraphDatabaseSettings.log_queries_early_raw_logging_enabled));
                graph.run("CALL dbms.setConfigValue('db.logs.query.early_raw_logging_enabled', '')")
                        .consume();
                assertFalse(config.get(GraphDatabaseSettings.log_queries_early_raw_logging_enabled));
            }
        }
    }

    @Test
    void configurationOutcomesReachTheSecurityLogAndNeverExposeValuesThereInFailuresOrDebug(@TempDir Path home)
            throws Exception {
        var debug = home.resolve("debug.log");
        var xml = home.resolve("logs.xml");
        // The server logs through this configuration (diagnostics at DEBUG); the security log goes to the files
        // SecurityLogFile reads, whose own configuration is not used.
        var log = SecurityLogFile.in(home.resolve("logs"));
        Files.writeString(
                xml,
                """
            <Configuration status="ERROR"><Appenders>
            <File name="Debug" fileName="%s"><PatternLayout pattern="%%c %%m%%n%%ex"/></File>
            <File name="Security" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
            <File name="Json" fileName="%s"><JsonTemplateLayout
                eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
            </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="Debug"/></Root>
            <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Security"/>
              <AppenderRef ref="Json"/></Logger>
            </Loggers></Configuration>
            """
                        .formatted(
                                debug,
                                home.resolve("logs").resolve("security.log"),
                                home.resolve("logs").resolve("security.json")));
        String secret = "operational-config-value-canary.example";
        String invalid = "operational-invalid-value-canary";
        String nested = "operational-nested-cause-canary";
        String suppressed = "operational-suppressed-cause-canary";
        try (var server = ProcedureServers.start(builder -> builder.withConfig(BoltConnector.enabled, true)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.data_directory, home)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, xml))) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            var config = ((GraphDatabaseAPI) server.defaultDatabaseService())
                    .getDependencyResolver()
                    .resolveDependency(Config.class);
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var graph = admin.session()) {
                String setting = "dbms.routing.client_side.enforce_for_domains";
                graph.run("CALL dbms.setConfigValue($setting,$value)", Map.of("setting", setting, "value", secret))
                        .consume();
                assertTrue(graph.run("SHOW SETTINGS $name YIELD value RETURN value", Map.of("name", setting))
                        .single()
                        .get("value")
                        .asString()
                        .contains(secret));
                var failure = assertThrows(Exception.class, () -> graph.run(
                                "CALL dbms.setConfigValue('db.logs.query.enabled',$value)", Map.of("value", invalid))
                        .consume());
                assertFalse(stack(failure).contains(invalid), "Nested client failure must omit rejected values");
                config.addListener(
                        GraphDatabaseSettings.client_side_router_enforce_for_domains, (oldValue, newValue) -> {
                            var problem =
                                    new IllegalStateException("listener failed", new IllegalArgumentException(nested));
                            problem.addSuppressed(new IllegalStateException(suppressed));
                            throw problem;
                        });
                var listenerFailure = assertThrows(Exception.class, () -> graph.run(
                                "CALL dbms.setConfigValue($setting,'changed.example')", Map.of("setting", setting))
                        .consume());
                assertTrue(
                        listenerFailure.getMessage().contains("effects may have occurred"),
                        listenerFailure.getMessage());
                assertFalse(stack(listenerFailure).contains(nested));
                assertFalse(stack(listenerFailure).contains(suppressed));
                assertTrue(
                        config.get(GraphDatabaseSettings.client_side_router_enforce_for_domains)
                                .contains("changed.example"),
                        "A listener failure does not undo the actual setting effect");
                // One line per call: the completed change at INFO, the two failures at WARN.
                var events = log.actionEvents().stream()
                        .filter(event -> "dbms.setConfigValue".equals(event.get("action")))
                        .toList();
                assertEquals(
                        List.of("COMPLETED", "FAILED", "FAILED"),
                        events.stream().map(event -> event.get("outcome")).toList(),
                        events.toString());
                assertEquals(
                        2,
                        events.stream()
                                .filter(event -> "FAILED".equals(event.get("outcome"))
                                        && "EFFECTS_POSSIBLE".equals(event.get("reason")))
                                .count());
                assertTrue(events.stream().allMatch(e -> "neo4j".equals(e.get("authenticatedUser"))));
                assertTrue(events.stream().anyMatch(e -> ("setting:" + setting).equals(e.get("resource"))));
                assertEquals(
                        1,
                        log.matching("INFO", "action=dbms.setConfigValue", "outcome=COMPLETED")
                                .size(),
                        log.text());
                var failed = log.matching("action=dbms.setConfigValue", "outcome=FAILED", "reason=EFFECTS_POSSIBLE");
                assertEquals(2, failed.size(), log.text());
                assertTrue(failed.stream().allMatch(line -> line.startsWith("WARN")), failed.toString());
                String evidence = events + log.text() + log.entries();
                for (String canary : List.of(secret, invalid, nested, suppressed))
                    assertFalse(evidence.contains(canary), "The security log exposed " + canary);
                // The rejected value changed nothing.
                assertEquals(
                        "VERBOSE",
                        graph.run("SHOW SETTINGS 'db.logs.query.enabled' YIELD value RETURN value")
                                .single()
                                .get("value")
                                .asString());
            }
        }
        String output = Files.readString(debug);
        assertTrue(output.contains("dbms.routing.client_side.enforce_for_domains changed to"));
        assertTrue(
                output.lines()
                        .anyMatch(line -> line.contains("dbms.routing.client_side.enforce_for_domains changed to")
                                && line.contains("neo4j")),
                "Config diagnostic must retain actor alongside the setting");
        for (String canary : List.of(secret, invalid, nested, suppressed))
            assertFalse(output.contains(canary), "DEBUG output exposed " + canary);
    }

    private static String stack(Throwable failure) {
        var text = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(text));
        return text.toString();
    }
}
