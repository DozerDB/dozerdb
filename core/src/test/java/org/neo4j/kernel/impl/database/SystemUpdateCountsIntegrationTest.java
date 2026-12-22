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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;

/**
 * The system update count and the no-effect notifications of every role and privilege command shape, over Bolt (the
 * driver's summary counters) and over the HTTP API ({@code includeStats}). The counts follow Neo4j's shared counting
 * code: one update per planned step that changed the system graph, none for a step without effect, which keeps its
 * notification.
 */
class SystemUpdateCountsIntegrationTest {
    private static final String PASSWORD = "admin-password-123";
    private static final String NO_EFFECT = "Neo.ClientNotification.Security.CommandHasNoEffect";
    private static final String IMPOSSIBLE = "Neo.ClientNotification.Security.ImpossibleRevokeCommand";
    private static final Set<String> BUILT_IN_ROLES =
            Set.of("PUBLIC", "reader", "editor", "publisher", "architect", "admin");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A command, the state it runs on, and what Neo4j reports for it. */
    private record Row(List<String> setup, String command, int updates, List<String> notifications) {}

    private static Row row(String command, int updates, String... setup) {
        return new Row(List.of(setup), command, updates, List.of());
    }

    private static Row noEffect(String command, int updates, List<String> notifications, String... setup) {
        return new Row(List.of(setup), command, updates, notifications);
    }

    private static String hasNoEffect(String code, String subCommand) {
        return code + " `" + subCommand + "` has no effect.";
    }

    /** An impossible revoke: its title and the cause its description opens with. */
    private static String impossible(String subCommand, String cause) {
        return hasNoEffect(IMPOSSIBLE, subCommand) + " " + cause;
    }

    private static final String[] USERS = {
        "CREATE USER u1 SET PASSWORD 'user-password-123' CHANGE NOT REQUIRED",
        "CREATE USER u2 SET PASSWORD 'user-password-123' CHANGE NOT REQUIRED",
        "CREATE USER u3 SET PASSWORD 'user-password-123' CHANGE NOT REQUIRED"
    };

    private static String[] with(String[] first, String... rest) {
        var all = new ArrayList<>(List.of(first));
        all.addAll(List.of(rest));
        return all.toArray(String[]::new);
    }

    private static final List<Row> ROWS = List.of(
            // Roles
            row("CREATE ROLE r", 1),
            row("CREATE ROLE r IF NOT EXISTS", 1),
            row("CREATE ROLE r IF NOT EXISTS", 0, "CREATE ROLE r"),
            row("CREATE OR REPLACE ROLE r", 1),
            row("CREATE OR REPLACE ROLE r", 2, "CREATE ROLE r"),
            row("CREATE ROLE r AS COPY OF s", 1, "CREATE ROLE s"),
            row("CREATE ROLE r AS COPY OF s", 2, "CREATE ROLE s", "GRANT TRAVERSE ON GRAPH * NODES A TO s"),
            row(
                    "CREATE ROLE r AS COPY OF s",
                    3,
                    "CREATE ROLE s",
                    "GRANT TRAVERSE ON GRAPH * NODES A TO s",
                    "DENY TRAVERSE ON GRAPH * NODES B TO s"),
            row("RENAME ROLE a TO b", 1, "CREATE ROLE a"),
            row("RENAME ROLE a IF EXISTS TO b", 0),
            row("DROP ROLE r", 1, "CREATE ROLE r"),
            row("DROP ROLE r IF EXISTS", 0),
            row("GRANT ROLE r TO u1", 1, with(USERS, "CREATE ROLE r")),
            noEffect(
                    "GRANT ROLE r TO u1",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "GRANT ROLE r TO u1")),
                    with(USERS, "CREATE ROLE r", "GRANT ROLE r TO u1")),
            row("GRANT ROLES a, b TO u1, u2, u3", 6, with(USERS, "CREATE ROLE a", "CREATE ROLE b")),
            noEffect(
                    "GRANT ROLES a, b TO u1, u2, u3",
                    5,
                    List.of(hasNoEffect(NO_EFFECT, "GRANT ROLE a TO u1")),
                    with(USERS, "CREATE ROLE a", "CREATE ROLE b", "GRANT ROLE a TO u1")),
            row("REVOKE ROLE r FROM u1", 1, with(USERS, "CREATE ROLE r", "GRANT ROLE r TO u1")),
            noEffect(
                    "REVOKE ROLE r FROM u1",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE ROLE r FROM u1")),
                    with(USERS, "CREATE ROLE r")),
            noEffect(
                    "REVOKE ROLE r FROM u1",
                    0,
                    List.of(impossible("REVOKE ROLE r FROM u1", "Role does not exist.")),
                    USERS),
            noEffect(
                    "REVOKE ROLE r FROM missing",
                    0,
                    List.of(impossible("REVOKE ROLE r FROM missing", "User does not exist.")),
                    "CREATE ROLE r"),
            row(
                    "REVOKE ROLES a, b FROM u1, u2, u3",
                    6,
                    with(USERS, "CREATE ROLE a", "CREATE ROLE b", "GRANT ROLES a, b TO u1, u2, u3")),
            // Graph privileges
            row("GRANT TRAVERSE ON GRAPH * TO r", 2, "CREATE ROLE r"),
            noEffect(
                    "GRANT TRAVERSE ON GRAPH * TO r",
                    0,
                    List.of(
                            hasNoEffect(NO_EFFECT, "GRANT TRAVERSE ON GRAPH * NODES * TO r"),
                            hasNoEffect(NO_EFFECT, "GRANT TRAVERSE ON GRAPH * RELATIONSHIPS * TO r")),
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * TO r"),
            row("GRANT TRAVERSE ON GRAPH * TO a, b", 4, "CREATE ROLE a", "CREATE ROLE b"),
            row("GRANT TRAVERSE ON GRAPH neo4j NODES A TO r", 1, "CREATE ROLE r"),
            row("GRANT TRAVERSE ON GRAPH neo4j NODES A, B TO r", 2, "CREATE ROLE r"),
            row("GRANT TRAVERSE ON GRAPH neo4j ELEMENTS A TO r", 2, "CREATE ROLE r"),
            row("GRANT READ {p, q} ON GRAPH * NODES A TO r", 2, "CREATE ROLE r"),
            row("GRANT READ {*} ON GRAPH * NODES A TO r", 1, "CREATE ROLE r"),
            row("GRANT MATCH {*} ON GRAPH * TO r", 2, "CREATE ROLE r"),
            row("GRANT MATCH {p, q} ON GRAPH * NODES Message TO r", 2, "CREATE ROLE r"),
            row("DENY MATCH {*} ON GRAPH * NODES Account TO r", 1, "CREATE ROLE r"),
            row("GRANT WRITE ON GRAPH * TO r", 2, "CREATE ROLE r"),
            row("DENY WRITE ON GRAPH * TO r", 2, "CREATE ROLE r"),
            row("GRANT CREATE ON GRAPH * ELEMENTS * TO r", 2, "CREATE ROLE r"),
            row("DENY CREATE ON GRAPH * NODES foo TO r", 1, "CREATE ROLE r"),
            row("GRANT SET PROPERTY {*} ON GRAPH * ELEMENTS * TO r", 2, "CREATE ROLE r"),
            row("GRANT MERGE {*} ON GRAPH * ELEMENTS * TO r", 2, "CREATE ROLE r"),
            row("GRANT SET LABEL * ON GRAPH * TO r", 1, "CREATE ROLE r"),
            row("GRANT SET LABEL p, q ON GRAPH * TO r", 2, "CREATE ROLE r"),
            row("DENY REMOVE LABEL foo ON GRAPH * TO r", 1, "CREATE ROLE r"),
            row("GRANT ALL GRAPH PRIVILEGES ON GRAPH * TO r", 1, "CREATE ROLE r"),
            row("DENY TRAVERSE ON GRAPH * NODES A TO r", 1, "CREATE ROLE r"),
            row("GRANT TRAVERSE ON GRAPH * RELATIONSHIPS R TO r", 1, "CREATE ROLE r"),
            row("GRANT TRAVERSE ON GRAPH * RELATIONSHIPS R, S TO r", 2, "CREATE ROLE r"),
            row("DENY READ {p} ON GRAPH * RELATIONSHIPS * TO r", 1, "CREATE ROLE r"),
            // Database privileges
            row("GRANT ACCESS ON DATABASE * TO r", 1, "CREATE ROLE r"),
            row("GRANT ACCESS ON DATABASES neo4j, system TO r", 2, "CREATE ROLE r"),
            row("GRANT ALL DATABASE PRIVILEGES ON DATABASE neo4j TO r", 1, "CREATE ROLE r"),
            row("GRANT SHOW TRANSACTION (u1, u2) ON DATABASE * TO r", 2, with(USERS, "CREATE ROLE r")),
            noEffect(
                    "GRANT ACCESS ON DATABASE * TO r",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "GRANT ACCESS ON DATABASE * TO r")),
                    "CREATE ROLE r",
                    "GRANT ACCESS ON DATABASE * TO r"),
            // DBMS and load privileges
            row("GRANT CREATE ROLE ON DBMS TO r", 1, "CREATE ROLE r"),
            row("DENY USER MANAGEMENT ON DBMS TO r", 1, "CREATE ROLE r"),
            row("GRANT EXECUTE PROCEDURE db.labels, db.relationshipTypes ON DBMS TO r", 2, "CREATE ROLE r"),
            row("GRANT LOAD ON ALL DATA TO r", 1, "CREATE ROLE r"),
            // Revokes
            row(
                    "REVOKE GRANT TRAVERSE ON GRAPH * NODES Post FROM r",
                    1,
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * NODES Post TO r"),
            noEffect(
                    "REVOKE GRANT TRAVERSE ON GRAPH * NODES Post FROM r",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE GRANT TRAVERSE ON GRAPH * NODE Post FROM r")),
                    "CREATE ROLE r"),
            noEffect(
                    "REVOKE TRAVERSE ON GRAPH * FROM r",
                    2,
                    List.of(
                            hasNoEffect(NO_EFFECT, "REVOKE DENY TRAVERSE ON GRAPH * NODES * FROM r"),
                            hasNoEffect(NO_EFFECT, "REVOKE DENY TRAVERSE ON GRAPH * RELATIONSHIPS * FROM r")),
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * TO r"),
            row(
                    "REVOKE TRAVERSE ON GRAPH * NODES A FROM r",
                    2,
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * NODES A TO r",
                    "DENY TRAVERSE ON GRAPH * NODES A TO r"),
            noEffect(
                    "REVOKE ACCESS ON DATABASE * FROM r",
                    1,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE DENY ACCESS ON DATABASE * FROM r")),
                    "CREATE ROLE r",
                    "GRANT ACCESS ON DATABASE * TO r"),
            row(
                    "REVOKE DENY TRAVERSE ON GRAPH * NODES A FROM r",
                    1,
                    "CREATE ROLE r",
                    "DENY TRAVERSE ON GRAPH * NODES A TO r"),
            noEffect(
                    "REVOKE DENY TRAVERSE ON GRAPH * NODES A FROM r",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE DENY TRAVERSE ON GRAPH * NODE A FROM r")),
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * NODES A TO r"),
            row(
                    "REVOKE GRANT TRAVERSE ON GRAPH * RELATIONSHIPS R FROM r",
                    1,
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * RELATIONSHIPS R TO r"),
            row(
                    "REVOKE GRANT START ON DATABASE neo4j FROM r",
                    1,
                    "CREATE ROLE r",
                    "GRANT START ON DATABASE neo4j TO r"),
            row("REVOKE GRANT CREATE ROLE ON DBMS FROM r", 1, "CREATE ROLE r", "GRANT CREATE ROLE ON DBMS TO r"),
            noEffect(
                    "REVOKE CREATE ROLE ON DBMS FROM r",
                    1,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE DENY CREATE ROLE ON DBMS FROM r")),
                    "CREATE ROLE r",
                    "GRANT CREATE ROLE ON DBMS TO r"),
            row(
                    "REVOKE EXECUTE PROCEDURE db.labels ON DBMS FROM r",
                    2,
                    "CREATE ROLE r",
                    "GRANT EXECUTE PROCEDURE db.labels ON DBMS TO r",
                    "DENY EXECUTE PROCEDURE db.labels ON DBMS TO r"),
            noEffect(
                    "REVOKE LOAD ON ALL DATA FROM r",
                    1,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE GRANT LOAD ON ALL DATA FROM r")),
                    "CREATE ROLE r",
                    "DENY LOAD ON ALL DATA TO r"),
            noEffect(
                    "REVOKE TRAVERSE ON GRAPH * NODES A FROM missing",
                    0,
                    List.of(
                            impossible("REVOKE GRANT TRAVERSE ON GRAPH * NODE A FROM missing", "Role does not exist."),
                            impossible("REVOKE DENY TRAVERSE ON GRAPH * NODE A FROM missing", "Role does not exist."))),
            noEffect(
                    "REVOKE GRANT ACCESS ON DATABASE * FROM missing",
                    0,
                    List.of(impossible("REVOKE GRANT ACCESS ON DATABASE * FROM missing", "Role does not exist."))),
            noEffect(
                    "REVOKE GRANT ACCESS ON DATABASE nosuchdb FROM r",
                    0,
                    List.of(impossible(
                            "REVOKE GRANT ACCESS ON DATABASE nosuchdb FROM r", "Database `nosuchdb` does not exist.")),
                    "CREATE ROLE r"),
            // Cypher 25: the same planner steps, so the same counts and no-effect notifications
            row("CYPHER 25 CREATE OR REPLACE ROLE r", 2, "CREATE ROLE r"),
            row("CYPHER 25 GRANT ROLE r TO u1", 1, with(USERS, "CREATE ROLE r")),
            noEffect(
                    "CYPHER 25 REVOKE ROLE r FROM u1",
                    0,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE ROLE r FROM u1")),
                    with(USERS, "CREATE ROLE r")),
            row("CYPHER 25 GRANT TRAVERSE ON GRAPH * TO r", 2, "CREATE ROLE r"),
            noEffect(
                    "CYPHER 25 REVOKE TRAVERSE ON GRAPH * FROM r",
                    2,
                    List.of(
                            hasNoEffect(NO_EFFECT, "REVOKE DENY TRAVERSE ON GRAPH * NODES * FROM r"),
                            hasNoEffect(NO_EFFECT, "REVOKE DENY TRAVERSE ON GRAPH * RELATIONSHIPS * FROM r")),
                    "CREATE ROLE r",
                    "GRANT TRAVERSE ON GRAPH * TO r"),
            // Privileges only the calendar line's Cypher 25 has
            row("CYPHER 25 GRANT SET DATABASE ACCESS ON DATABASE neo4j TO r", 1, "CREATE ROLE r"),
            row("CYPHER 25 DENY SET DATABASE ACCESS ON DATABASE neo4j TO r", 1, "CREATE ROLE r"),
            row("CYPHER 25 GRANT SET DATABASE DEFAULT LANGUAGE ON DATABASE neo4j TO r", 1, "CREATE ROLE r"),
            noEffect(
                    "CYPHER 25 REVOKE SET DATABASE ACCESS ON DATABASE neo4j FROM r",
                    1,
                    List.of(hasNoEffect(NO_EFFECT, "REVOKE DENY SET DATABASE ACCESS ON DATABASE neo4j FROM r")),
                    "CREATE ROLE r",
                    "CYPHER 25 GRANT SET DATABASE ACCESS ON DATABASE neo4j TO r"),
            row("CYPHER 25 GRANT SHOW USER CREDENTIALS ON DBMS TO r", 1, "CREATE ROLE r"),
            row("CYPHER 25 GRANT SHOW USER METADATA ON DBMS TO r", 1, "CREATE ROLE r"));

    /**
     * In Cypher 25 an impossible revoke is an error, not a notification: 42001, caused by 42NA8 naming the planner's
     * text of the step, caused by the missing role (42N10), user (42N09) or database (42N00). The command changes
     * nothing.
     */
    @Test
    void cypher25ImpossibleRevokesFailWithNeo4jsErrorChain() throws Exception {
        record Impossible(List<String> setup, String command, String step, String missing) {}
        var cases = List.of(
                new Impossible(List.of(USERS), "CYPHER 25 REVOKE ROLE r FROM u1", "REVOKE ROLE r FROM u1", "42N10"),
                new Impossible(
                        List.of("CREATE ROLE r"),
                        "CYPHER 25 REVOKE ROLE r FROM missing",
                        "REVOKE ROLE r FROM missing",
                        "42N09"),
                new Impossible(
                        List.of(),
                        "CYPHER 25 REVOKE GRANT ACCESS ON DATABASE * FROM missing",
                        "REVOKE GRANT ACCESS ON DATABASE * FROM missing",
                        "42N10"),
                new Impossible(
                        List.of("CREATE ROLE r"),
                        "CYPHER 25 REVOKE GRANT ACCESS ON DATABASE nosuchdb FROM r",
                        "REVOKE GRANT ACCESS ON DATABASE nosuchdb FROM r",
                        "42N00"));
        try (Neo4j server = start()) {
            var failures = new ArrayList<String>();
            try (Driver admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    Session system = admin.session(SessionConfig.forDatabase("system"))) {
                for (var c : cases) {
                    reset(system);
                    for (var statement : c.setup()) system.run(statement).consume();
                    try {
                        system.run(c.command()).consume();
                        failures.add("`" + c.command() + "` did not fail");
                    } catch (org.neo4j.driver.exceptions.ClientException e) {
                        var chain = new ArrayList<String>();
                        for (org.neo4j.driver.exceptions.Neo4jException status = e;
                                status != null;
                                status = status.gqlCause().orElse(null)) chain.add(status.gqlStatus());
                        var expected = List.of("42001", "42NA8", c.missing());
                        if (!expected.equals(chain))
                            failures.add("`" + c.command() + "`: expected " + expected + ", got " + chain + " ("
                                    + e.getMessage() + ")");
                        else if (!e.gqlCause().orElseThrow().statusDescription().contains(c.step()))
                            failures.add("`" + c.command() + "`: 42NA8 does not name `" + c.step() + "`: "
                                    + e.gqlCause().orElseThrow().statusDescription());
                    }
                }
            }
            if (!failures.isEmpty()) fail(failures.size() + " cases differ:\n" + String.join("\n", failures));
        }
    }

    /** What one protocol reported for a command. */
    private record Report(int updates, boolean containsUpdates, List<String> notifications) {}

    @Test
    void everyRoleAndPrivilegeCommandReportsNeo4jsSystemUpdateCountOverBoltAndHttp() throws Exception {
        try (Neo4j server = start()) {
            var client = HttpClient.newHttpClient();
            var failures = new ArrayList<String>();
            try (Driver admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    Session system = admin.session(SessionConfig.forDatabase("system"))) {
                for (var row : ROWS) {
                    for (var protocol : List.of("bolt", "http")) {
                        reset(system);
                        for (var statement : row.setup()) system.run(statement).consume();
                        var report = protocol.equals("bolt") ? bolt(system, row.command()) : http(client, server, row);
                        var expected = new Report(
                                row.updates(),
                                row.updates() > 0,
                                row.notifications().stream().sorted().toList());
                        if (!expected.equals(report))
                            failures.add(protocol + " `" + row.command() + "` after " + row.setup() + ": expected "
                                    + expected + ", got " + report);
                    }
                }
            }
            if (!failures.isEmpty()) fail(failures.size() + " rows differ:\n" + String.join("\n", failures));
        }
    }

    /**
     * A command that fails after one of its steps made a change (the change is rolled back) leaves no count behind:
     * the next commands on the same session, and over HTTP, report only their own steps.
     */
    @Test
    void aFailedStepLeavesNoCountForTheNextCommand() throws Exception {
        String[] failing = {
            // The first step grants role a, the second fails on the missing role.
            "GRANT ROLES a, missing TO u1",
            // The first step drops role a under CREATE OR REPLACE, the next one fails on the missing source role.
            "CREATE OR REPLACE ROLE a AS COPY OF missing",
            "DROP ROLE PUBLIC"
        };
        try (Neo4j server = start()) {
            var client = HttpClient.newHttpClient();
            try (Driver admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                    Session system = admin.session(SessionConfig.forDatabase("system"))) {
                reset(system);
                system.run(USERS[0]).consume();
                system.run("CREATE ROLE a").consume();
                for (int round = 0; round < 20; round++) {
                    for (var command : failing) {
                        try {
                            system.run(command).consume();
                            fail("`" + command + "` must fail");
                        } catch (org.neo4j.driver.exceptions.ClientException expected) {
                            // the command failed, as it must
                        }
                        JsonNode refused = post(client, server, command);
                        assertEquals(1, refused.get("errors").size(), refused.toString());
                    }
                    assertEquals(
                            new Report(0, false, List.of()),
                            bolt(system, "CREATE ROLE a IF NOT EXISTS"),
                            "round " + round + ": the failed commands rolled back and counted nothing");
                    assertEquals(new Report(1, true, List.of()), bolt(system, "GRANT ROLE a TO u1"), "round " + round);
                    assertEquals(
                            new Report(1, true, List.of()),
                            http(client, server, row("REVOKE ROLE a FROM u1", 1)),
                            "round " + round);
                }
            }
        }
    }

    private static Neo4j start() {
        Neo4j server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build();
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
            initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + PASSWORD + "'")
                    .consume();
        }
        return server;
    }

    private static void reset(Session system) {
        for (var role : system.run("SHOW ALL ROLES YIELD role RETURN role")
                .list(r -> r.get(0).asString()))
            if (!BUILT_IN_ROLES.contains(role))
                system.run("DROP ROLE $name", Map.of("name", role)).consume();
        for (var user : system.run("SHOW USERS YIELD user RETURN user")
                .list(r -> r.get(0).asString()))
            if (!user.equals("neo4j"))
                system.run("DROP USER $name", Map.of("name", user)).consume();
        assertEquals(
                0,
                system.run(
                                "SHOW ALL ROLES YIELD role WHERE NOT role IN $builtIn RETURN role",
                                Map.of("builtIn", List.copyOf(BUILT_IN_ROLES)))
                        .list()
                        .size());
    }

    /** A notification as the rows list it: code and title, and for an impossible revoke the cause it names. */
    private static String line(String code, String title, String description) {
        if (!code.equals(IMPOSSIBLE)) return code + " " + title;
        int end = description.indexOf(" Make sure");
        return code + " " + title + " " + (end < 0 ? description : description.substring(0, end));
    }

    private static Report bolt(Session system, String command) {
        var summary = system.run(command).consume();
        return new Report(
                summary.counters().systemUpdates(),
                summary.counters().containsSystemUpdates(),
                summary.notifications().stream()
                        .filter(n -> n.code().startsWith("Neo.ClientNotification.Security."))
                        .map(n -> line(n.code(), n.title(), n.description()))
                        .sorted()
                        .toList());
    }

    /** One statement on the system database over the HTTP API, with its statistics. */
    private static JsonNode post(HttpClient client, Neo4j server, String statement) throws Exception {
        String body = JSON.writeValueAsString(
                Map.of("statements", List.of(Map.of("statement", statement, "includeStats", true))));
        var response = client.send(
                HttpRequest.newBuilder(server.httpURI().resolve("db/system/tx/commit"))
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(("neo4j:" + PASSWORD).getBytes(StandardCharsets.UTF_8)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static Report http(HttpClient client, Neo4j server, Row row) throws Exception {
        JsonNode json = post(client, server, row.command());
        assertEquals(0, json.get("errors").size(), json.toString());
        JsonNode stats = json.get("results").get(0).get("stats");
        var notifications = new ArrayList<String>();
        JsonNode listed = json.get("notifications");
        if (listed != null)
            for (var n : listed) {
                String code = n.get("code").asText();
                if (code.startsWith("Neo.ClientNotification.Security."))
                    notifications.add(line(
                            code, n.get("title").asText(), n.get("description").asText()));
            }
        return new Report(
                stats.get("system_updates").asInt(),
                stats.get("contains_system_updates").asBoolean(),
                notifications.stream().sorted().toList());
    }
}
