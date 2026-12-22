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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.fleetmanagement.FleetManagementSettings;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;

/**
 * Neo4j's fleet management module (the Aura console connector) is off unless {@code dbms.fleet_manager.enabled} is
 * set explicitly; an explicit {@code true} keeps Neo4j's behaviour and logs a warning.
 */
class FleetManagementDefaultIntegrationTest {
    private static final String ADMIN_PASSWORD = "admin-password-123";
    private static final String SETTING = "dbms.fleet_manager.enabled";
    private static final String WARNING = SETTING + "=true: Neo4j's fleet management is on. Once an administrator"
            + " registers a token with fleetManagement.registerToken, this server reports its configuration, topology,"
            + " metrics, query reports, security log entries and diagnostics reports to Neo4j's Aura service."
            + " DozerDB does not support or review that service. Remove the setting to keep it off.";
    /** The thread the module's scheduler runs on while it is started. */
    private static final String THREAD = "neo4j.FleetManagement";

    @TempDir
    Path directory;

    @Test
    void fleetManagementIsOffWhenTheSettingIsAbsent() throws IOException {
        try (var server = server("absent").build();
                var admin = administrator(server)) {
            assertEquals("false", settingValue(admin));
            assertEquals(List.of(), fleetProcedures(admin));
            var refused = assertThrows(ClientException.class, () -> status(admin));
            assertEquals("Neo.ClientError.Procedure.ProcedureNotFound", refused.code(), refused.getMessage());
            // A started module keeps its scheduler thread for as long as the server runs; a thread of an earlier
            // server of this class may take a moment to end.
            WaitLimit.until("no fleet management thread runs", () -> !fleetThreadRuns());
            assertFalse(userLog(server).contains(SETTING), userLog(server));
            assertFalse(debugLog("absent").contains(WARNING));
        }
    }

    @Test
    void anExplicitTrueKeepsNeo4jsBehaviourAndWarnsOnce() throws IOException {
        try (var server = server("true")
                        .withConfig(FleetManagementSettings.fleet_manager_enabled, true)
                        .build();
                var admin = administrator(server)) {
            assertEquals("true", settingValue(admin));
            assertTrue(
                    fleetProcedures(admin).contains("fleetManagement.status"),
                    fleetProcedures(admin).toString());
            // Neo4j's answer before a token is registered.
            var status = status(admin);
            assertEquals(false, status.get("active"));
            assertEquals(false, status.get("connected"));
            assertTrue(fleetThreadRuns(), "no fleet management thread runs");
            assertEquals(1, occurrences(userLog(server), WARNING), userLog(server));
            WaitLimit.until(
                    "the warning is in the debug log",
                    () -> debugLog("true").contains("WARN  " + WARNING),
                    () -> "no warning in " + debugLog("true"));
            assertEquals(1, occurrences(debugLog("true"), WARNING), debugLog("true"));
        }
    }

    @Test
    void anExplicitFalseIsKeptWithoutAWarning() throws IOException {
        try (var server = server("false")
                        .withConfig(FleetManagementSettings.fleet_manager_enabled, false)
                        .build();
                var admin = administrator(server)) {
            assertEquals("false", settingValue(admin));
            assertEquals(List.of(), fleetProcedures(admin));
            assertFalse(userLog(server).contains(SETTING), userLog(server));
        }
    }

    private Neo4jBuilder server(String name) throws IOException {
        var logs = Files.createDirectories(directory.resolve(name));
        Files.writeString(logs.resolve("logs.xml"), """
            <Configuration status="ERROR"><Appenders>
              <File name="Debug" fileName="%s"><PatternLayout pattern="%%-5p %%m%%n"/></File>
            </Appenders><Loggers><Root level="INFO"><AppenderRef ref="Debug"/></Root></Loggers></Configuration>
            """.formatted(logs.resolve("debug.log")));
        return DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logs.resolve("logs.xml"));
    }

    private String debugLog(String name) {
        var log = directory.resolve(name).resolve("debug.log");
        try {
            return Files.exists(log) ? Files.readString(log) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Driver administrator(Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
            initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN_PASSWORD))
                    .consume();
        }
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
    }

    private static String settingValue(Driver admin) {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            return session.run(
                            "SHOW SETTINGS YIELD name, value WHERE name = $name RETURN value", Map.of("name", SETTING))
                    .single()
                    .get("value")
                    .asString();
        }
    }

    private static List<String> fleetProcedures(Driver admin) {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            return session.run("SHOW PROCEDURES YIELD name WHERE name STARTS WITH 'fleetManagement.' RETURN name"
                            + " ORDER BY name")
                    .list(row -> row.get("name").asString());
        }
    }

    private static Map<String, Object> status(Driver admin) {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            return session.run("CALL fleetManagement.status()").single().asMap();
        }
    }

    private static boolean fleetThreadRuns() {
        return Thread.getAllStackTraces().keySet().stream()
                .anyMatch(thread -> thread.isAlive() && thread.getName().equals(THREAD));
    }

    private static String userLog(Neo4j server) {
        var out = new ByteArrayOutputStream();
        server.printLogs(new PrintStream(out, true, StandardCharsets.UTF_8));
        return out.toString(StandardCharsets.UTF_8);
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) count++;
        return count;
    }
}
