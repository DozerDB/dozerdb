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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;

/**
 * {@code internal.cypher.security_aware_planner_ast_predicate_inserter_enabled=true} is ignored with a warning: the
 * planner would add traverse predicates from access-mode hints DozerDB does not implement yet, so restricted users
 * would lose rows and negated checks would invert. One server with the setting on and one without it hold the same
 * graph and the same users; every query a restricted user runs must give the same rows on both.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityAwarePlannerSettingIntegrationTest {
    private static final String ADMIN_PASSWORD = "admin-password-123";
    private static final String SETTING = "internal.cypher.security_aware_planner_ast_predicate_inserter_enabled";
    private static final String WARNING = "`" + SETTING + "=true` is not implemented in DozerDB yet and is ignored:"
            + " security-aware planning stays off. Remove the setting to silence this warning. Support is planned;"
            + " see \"Differences from Neo4j\".";

    private static final String GRAPH = "CREATE (a:Person {name:'a'}), (b:Person {name:'b'}),"
            + " (s:Person:Secret {name:'s'}), (c:Company {name:'c'}),"
            + " (a)-[:KNOWS]->(b), (a)-[:KNOWS]->(s), (b)-[:WORKS_AT]->(c), (s)-[:WORKS_AT]->(c)";

    /** Users and their roles' privileges: traverse everything with one deny, and a single granted label. */
    private static final Map<String, List<String>> USERS = Map.of(
            "denied",
            List.of(
                    "GRANT TRAVERSE ON GRAPH neo4j TO denied_role",
                    "GRANT READ {*} ON GRAPH neo4j TO denied_role",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Secret TO denied_role"),
            "single",
            List.of(
                    "GRANT TRAVERSE ON GRAPH neo4j NODES Person TO single_role",
                    "GRANT READ {*} ON GRAPH neo4j NODES Person TO single_role"));

    /** Read queries, each returning one column {@code v}; the guards answer false when the user can see Person a. */
    private static final List<String> QUERIES = List.of(
            "MATCH (n) RETURN n.name AS v ORDER BY v",
            "MATCH (n:Person) RETURN n.name AS v ORDER BY v",
            "MATCH (:Person {name:'a'})-[:KNOWS]->(m) RETURN m.name AS v ORDER BY v",
            "RETURN NOT EXISTS { MATCH (n:Person {name:'a'}) } AS v",
            "RETURN count { MATCH (n:Person) } = 0 AS v",
            "OPTIONAL MATCH (n:Person {name:'a'}) RETURN n.name AS v",
            "MATCH (p:Person) WHERE NOT EXISTS { MATCH (p)-[:KNOWS]->(:Secret) } RETURN p.name AS v ORDER BY v",
            "MATCH (p:Person) OPTIONAL MATCH (p)-[:WORKS_AT]->(c) RETURN p.name + '-' + coalesce(c.name, 'none') AS v"
                    + " ORDER BY v");

    private Path directory;
    private Neo4j on;
    private Neo4j off;

    @BeforeAll
    void start(@TempDir Path directory) throws IOException {
        this.directory = directory;
        on = server("on")
                .withConfig(GraphDatabaseInternalSettings.security_aware_planner_ast_predicate_inserter_enabled, true)
                .build();
        off = server("off").build();
        for (var server : List.of(on, off)) prepare(server);
    }

    @AfterAll
    void stop() {
        for (var server : new Neo4j[] {on, off}) if (server != null) server.close();
    }

    @Test
    void restrictedUsersGetTheSameRowsWithTheSettingOnAsWithoutIt() {
        for (var user : USERS.keySet()) {
            var withSetting = results(on, user);
            var without = results(off, user);
            assertEquals(without, withSetting, user + ": the rows differ with " + SETTING + "=true");
        }
        // The guards are meaningful: without the setting each restricted user can see Person a.
        for (var user : USERS.keySet()) {
            var without = results(off, user);
            assertEquals(List.of(false), without.get(QUERIES.get(3)), user);
            assertEquals(List.of(false), without.get(QUERIES.get(4)), user);
            assertEquals(List.of("a"), without.get(QUERIES.get(5)), user);
        }
        assertEquals(List.of("a", "b", "c"), results(off, "denied").get(QUERIES.get(0)));
        assertEquals(List.of("a", "b", "s"), results(off, "single").get(QUERIES.get(0)));
    }

    @Test
    void theSettingIsForcedOffWithOneWarningInTheOperatorAndDebugLogs() throws IOException {
        assertEquals(
                false,
                on.config().get(GraphDatabaseInternalSettings.security_aware_planner_ast_predicate_inserter_enabled));
        assertEquals(1, occurrences(userLog(on), WARNING), userLog(on));
        var debug = directory.resolve("on").resolve("debug.log");
        WaitLimit.until(
                "the warning is in " + debug,
                () -> Files.exists(debug) && Files.readString(debug).contains("WARN  " + WARNING),
                () -> "no warning in " + debug);
        assertEquals(1, occurrences(Files.readString(debug), WARNING), Files.readString(debug));
    }

    @Test
    void noWarningWhenTheSettingIsAbsentOrFalse() throws IOException {
        assertFalse(userLog(off).contains(SETTING), userLog(off));
        assertFalse(
                Files.readString(directory.resolve("off").resolve("debug.log")).contains(WARNING));
        try (var server = server("false")
                .withConfig(GraphDatabaseInternalSettings.security_aware_planner_ast_predicate_inserter_enabled, false)
                .build()) {
            prepare(server);
            assertEquals(List.of(false), results(server, "single").get(QUERIES.get(3)));
            assertFalse(userLog(server).contains(SETTING), userLog(server));
            assertFalse(Files.readString(directory.resolve("false").resolve("debug.log"))
                    .contains(WARNING));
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

    /** Sets the administrator's password, loads the graph and creates the restricted users. */
    private static void prepare(Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
            initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN_PASSWORD))
                    .consume();
        }
        try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
                var system = admin.session(SessionConfig.forDatabase("system"));
                var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run(GRAPH).consume();
            for (var user : USERS.entrySet()) {
                system.run("CREATE USER " + user.getKey() + " SET PASSWORD '" + user.getKey()
                                + "-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("CREATE ROLE " + user.getKey() + "_role").consume();
                system.run("GRANT ROLE " + user.getKey() + "_role TO " + user.getKey())
                        .consume();
                for (var privilege : user.getValue()) system.run(privilege).consume();
            }
        }
    }

    /** Each query's rows for {@code user}, in query order. */
    private static Map<String, List<Object>> results(Neo4j server, String user) {
        var rows = new LinkedHashMap<String, List<Object>>();
        try (Driver driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(user, user + "-password-123"));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            for (var query : QUERIES)
                rows.put(query, session.run(query).list(row -> row.get("v").asObject()));
        }
        return rows;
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
