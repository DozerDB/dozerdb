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

import org.dozerdb.security.SecurityLogFile;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.*;
import org.neo4j.harness.DozerDbBuilders;

class RolePolicyIntegrationTest {
    @Test
    void customRoleCopyIsASnapshotAndMembershipSurvivesRename() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build();
                var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
            initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                    .consume();
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("CREATE ROLE workload AS COPY OF reader").consume();
                system.run("GRANT ROLE workload TO worker").consume();
                system.run("RENAME ROLE workload TO reporting").consume();
                assertTrue(
                        system
                                .run("SHOW ROLES WITH USERS YIELD role, member WHERE role = 'reporting' RETURN member")
                                .list()
                                .stream()
                                .anyMatch(row -> row.get("member").asString().equals("worker")));
                system.run("REVOKE ROLE reporting FROM worker").consume();
                assertEquals(
                        0,
                        system.run("SHOW POPULATED ROLES YIELD role WHERE role = 'reporting' RETURN role")
                                .list()
                                .size());
                system.run("DROP ROLE reporting").consume();
                assertEquals(6, system.run("SHOW ROLES").list().size());
            }
        }
    }

    @Test
    void multipleRolesComposeGrantsDeniesAndEveryRevokeWithoutAdministrationEscalation() {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .build();
                var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
            initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                    .consume();
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                system.run("CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("CREATE ROLE allowance").consume();
                system.run("CREATE ROLE refusal").consume();
                system.run("GRANT ROLES allowance, refusal TO worker").consume();
                graph.run("CREATE (:Probe {value: 42})").consume();
                system.run("GRANT MATCH {*} ON GRAPH neo4j TO allowance").consume();
                try (var worker =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.basic("worker", "worker-password-123"))) {
                    // Independent expected sequence: grant, grant+deny, revoke grant, restore grant,
                    // revoke deny (reveals grant), unqualified revoke (removes both).
                    assertVisible(worker, 1);
                    system.run("DENY MATCH {*} ON GRAPH neo4j TO refusal").consume();
                    assertVisible(worker, 0);
                    system.run("REVOKE GRANT MATCH {*} ON GRAPH neo4j FROM allowance")
                            .consume();
                    assertVisible(worker, 0);
                    system.run("GRANT MATCH {*} ON GRAPH neo4j TO allowance").consume();
                    assertVisible(worker, 0);
                    assertEquals(
                            2,
                            system.run(
                                            "SHOW ROLE refusal PRIVILEGES YIELD access WHERE access = 'DENIED' RETURN access")
                                    .list()
                                    .size());
                    system.run("REVOKE DENY MATCH {*} ON GRAPH neo4j FROM refusal")
                            .consume();
                    assertVisible(worker, 1);
                    system.run("DENY MATCH {*} ON GRAPH neo4j TO allowance").consume();
                    system.run("REVOKE MATCH {*} ON GRAPH neo4j FROM allowance").consume();
                    assertVisible(worker, 0);
                    try (var userSystem = worker.session(SessionConfig.forDatabase("system"))) {
                        assertFalse(
                                userSystem.run("SHOW USER PRIVILEGES").list().isEmpty());
                        for (String forbidden : java.util.List.of(
                                "CREATE ROLE intruder",
                                "GRANT ROLE admin TO worker",
                                "GRANT ALL DBMS PRIVILEGES ON DBMS TO allowance",
                                "CREATE USER intruder SET PASSWORD 'password-123'"))
                            assertThrows(
                                    org.neo4j.driver.exceptions.ClientException.class,
                                    () -> userSystem.run(forbidden).consume());
                    }
                }
            }
        }
    }

    private static void assertVisible(Driver driver, int count) {
        try (var graph = driver.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(
                    count,
                    graph.run("MATCH (n:Probe) RETURN n.value AS value").list().size());
        }
    }

    @Test
    void inspectionCommandsRoundTripCopiesAndYieldTheCommandColumns() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            system.run("CREATE ROLE template AS COPY OF reader").consume();
            system.run("DENY READ {secret} ON GRAPH neo4j NODES Confidential TO template")
                    .consume();
            system.run("CREATE ROLE copied AS COPY OF template").consume();
            system.run("REVOKE DENY READ {secret} ON GRAPH neo4j NODES Confidential FROM template")
                    .consume();
            assertEquals(
                    1,
                    system.run("SHOW ROLE copied PRIVILEGES YIELD access WHERE access = 'DENIED' RETURN access")
                            .list()
                            .size());
            assertEquals(
                    0,
                    system.run("SHOW ROLE template PRIVILEGES YIELD access WHERE access = 'DENIED' RETURN access")
                            .list()
                            .size());
            var commands = system.run("CYPHER 5 SHOW ROLE copied PRIVILEGES AS COMMANDS")
                    .list();
            assertEquals(6, commands.size());
            assertEquals(java.util.List.of("command"), commands.get(0).keys());
            for (var command :
                    system.run("SHOW ROLE copied PRIVILEGES AS REVOKE COMMANDS").list())
                system.run(command.get("command").asString()).consume();
            assertTrue(system.run("SHOW ROLE copied PRIVILEGES").list().isEmpty());
            for (var command : commands)
                system.run(command.get("command").asString()).consume();
            assertEquals(6, system.run("SHOW ROLE copied PRIVILEGES").list().size());
            // Neo4j 5.26 command inspection yields `command` and `immutable`; the further metadata columns
            // belong to the calendar grammar.
            var detailed = system.run("SHOW ROLE copied PRIVILEGES AS COMMANDS YIELD *")
                    .list();
            assertEquals(
                    java.util.List.of("command", "immutable"), detailed.get(0).keys());
            assertFalse(detailed.get(0).get("immutable").asBoolean());
            assertFalse(system.run("SHOW SUPPORTED PRIVILEGES YIELD action WHERE action = 'create_user' RETURN action")
                    .list()
                    .isEmpty());
        }
    }

    @Test
    void roleReplacementCreatesMissingRolesAndRequiresBothPermissionsBeforeAnyEffect(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var fixture = new Fixture(null, log)) {
            var system = fixture.system;
            system.run("CREATE ROLE createonly").consume();
            system.run("CREATE ROLE droponly").consume();
            system.run("GRANT CREATE ROLE ON DBMS TO createonly").consume();
            system.run("GRANT DROP ROLE ON DBMS TO droponly").consume();
            fixture.userWithRoles("creator", "createonly");
            fixture.userWithRoles("dropper", "droponly");
            system.run("CREATE ROLE existing AS COPY OF reader").consume();
            fixture.userWithRoles("member", "existing");
            var before = system.run("SHOW ROLE existing PRIVILEGES YIELD * RETURN * ORDER BY action, segment")
                    .list();
            var events = eventIds(log);
            for (String name : java.util.List.of("creator", "dropper")) {
                try (var user = fixture.user(name);
                        var session = user.session(SessionConfig.forDatabase("system"))) {
                    for (String role : java.util.List.of("existing", "missing"))
                        assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> session.run(
                                        "CREATE OR REPLACE ROLE " + role)
                                .consume());
                }
            }
            assertEquals(
                    before,
                    system.run("SHOW ROLE existing PRIVILEGES YIELD * RETURN * ORDER BY action, segment")
                            .list());
            assertEquals(events, eventIds(log));
            assertEquals(
                    0,
                    system.run("SHOW ROLES YIELD role WHERE role = 'missing' RETURN role")
                            .list()
                            .size());
            // Neo4j 5.26 has one administration language; the explicit prefix and the default must both be accepted.
            for (String language : java.util.List.of("CYPHER 5 ", "")) {
                system.run(language + "CREATE OR REPLACE ROLE missing").consume();
                assertTrue(system.run("SHOW ROLE missing PRIVILEGES").list().isEmpty());
                system.run("DROP ROLE missing").consume();
            }
            system.run("CREATE OR REPLACE ROLE existing").consume();
            assertTrue(system.run("SHOW ROLE existing PRIVILEGES").list().isEmpty());
            assertEquals(
                    java.util.List.of("PUBLIC"),
                    system.run("SHOW USERS YIELD user, roles WHERE user = 'member' RETURN roles")
                            .single()
                            .get("roles")
                            .asList());
            assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> system.run("DROP ROLE missing")
                    .consume());
        }
    }

    @Test
    void userPrivilegeExportsReplayOnlyToTheSuppliedRoleAndCombineEquivalentRows() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            for (String role : java.util.List.of("sharedone", "sharedtwo")) {
                system.run("CREATE ROLE " + role).consume();
                system.run("GRANT READ {value} ON GRAPH neo4j NODES Probe TO " + role)
                        .consume();
                system.run("DENY READ {secret} ON GRAPH neo4j NODES Probe TO " + role)
                        .consume();
            }
            fixture.userWithRoles("firstuser", "sharedone, sharedtwo");
            fixture.userWithRoles("seconduser", "sharedtwo");
            var originals = system.run(
                            "SHOW ROLES PUBLIC, sharedone, sharedtwo PRIVILEGES YIELD * RETURN * ORDER BY role, action, access, segment")
                    .list(org.neo4j.driver.Record::asMap);
            system.run("CREATE ROLE destination").consume();
            // Neo4j 5.26 has one administration language; the explicit prefix and the default must both be accepted.
            for (String language : java.util.List.of("CYPHER 5 ", "")) {
                var grants = system.run(language + "SHOW USERS firstuser, seconduser PRIVILEGES AS COMMANDS")
                        .list();
                for (var row : grants)
                    system.run(row.get("command").asString(), java.util.Map.of("role", "destination"))
                            .consume();
                assertEquals(
                        6, system.run("SHOW ROLE destination PRIVILEGES").list().size());
                assertEquals(6, grants.size());
                assertTrue(grants.stream()
                        .allMatch(row -> row.get("command").asString().endsWith(" TO $role")));
                var revokes = system.run(language + "SHOW USERS firstuser, seconduser PRIVILEGES AS REVOKE COMMANDS")
                        .list();
                assertEquals(6, revokes.size());
                for (var row : revokes)
                    system.run(row.get("command").asString(), java.util.Map.of("role", "destination"))
                            .consume();
                assertTrue(system.run("SHOW ROLE destination PRIVILEGES").list().isEmpty());
                assertEquals(
                        originals,
                        system.run(
                                        "SHOW ROLES PUBLIC, sharedone, sharedtwo PRIVILEGES YIELD * RETURN * ORDER BY role, action, access, segment")
                                .list(org.neo4j.driver.Record::asMap));
            }
            try (var user = fixture.user("firstuser");
                    var own = user.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        6, own.run("SHOW USER PRIVILEGES AS COMMANDS").list().size());
            }
        }
    }

    @Test
    void userRoleAndPrivilegeAdministrationAreIndependentAndDeniesApplyToAdministrators() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            for (String role : java.util.List.of("accounts", "rolesonly", "policyonly", "restriction"))
                system.run("CREATE ROLE " + role).consume();
            system.run("GRANT CREATE USER ON DBMS TO accounts").consume();
            system.run("GRANT ROLE MANAGEMENT ON DBMS TO rolesonly").consume();
            system.run("GRANT PRIVILEGE MANAGEMENT ON DBMS TO policyonly").consume();
            fixture.userWithRoles("accountsuser", "accounts");
            fixture.userWithRoles("rolesuser", "rolesonly");
            fixture.userWithRoles("policyuser", "policyonly");
            fixture.userWithRoles("constrained", "admin, restriction");
            try (var accounts = fixture.user("accountsuser");
                    var roles = fixture.user("rolesuser");
                    var policy = fixture.user("policyuser");
                    var constrained = fixture.user("constrained");
                    var a = accounts.session(SessionConfig.forDatabase("system"));
                    var r = roles.session(SessionConfig.forDatabase("system"));
                    var p = policy.session(SessionConfig.forDatabase("system"));
                    var c = constrained.session(SessionConfig.forDatabase("system"))) {
                a.run("CREATE USER created SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                        .consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> a.run("CREATE ROLE forbidden")
                        .consume());
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> a.run("GRANT ROLE admin TO accountsuser").consume());
                r.run("CREATE ROLE delegated").consume();
                r.run("GRANT ROLE delegated TO created").consume();
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> r.run("GRANT CREATE USER ON DBMS TO delegated").consume());
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> r.run(
                                "CREATE USER forbidden SET PASSWORD 'worker-password-123'")
                        .consume());
                p.run("GRANT CREATE USER ON DBMS TO delegated").consume();
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> p.run("GRANT ROLE delegated TO policyuser").consume());
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> p.run("CREATE ROLE forbidden")
                        .consume());
                system.run("DENY CREATE USER ON DBMS TO restriction").consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> c.run(
                                "CREATE USER forbidden SET PASSWORD 'worker-password-123'")
                        .consume());
                c.run("CREATE ROLE permitted").consume();
                system.run("REVOKE DENY CREATE USER ON DBMS FROM restriction").consume();
                c.run("CREATE USER restored SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                        .consume();
            }
        }
    }

    @Test
    void roleInspectionHasNoCommandFormAndMissingRevokeTargetsWarn() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            system.run("CREATE ROLE inspectable").consume();
            fixture.userWithRoles("inspectee", "inspectable");
            // Neo4j 5.26 has no SHOW ROLES ... AS COMMANDS; role inspection is the row form.
            assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> system.run("SHOW ROLES AS COMMANDS")
                    .consume());
            assertEquals(
                    java.util.List.of("inspectee"),
                    system.run("SHOW ROLES WITH USERS YIELD role, member WHERE role = 'inspectable' RETURN member")
                            .list(row -> row.get("member").asString()));
            // A missing revoke target is a warning in Cypher 5, the only administration language of Neo4j 5.26.
            for (String command : java.util.List.of(
                    "REVOKE ROLE nonexistent FROM inspectee", "REVOKE MATCH {*} ON GRAPH neo4j FROM nonexistent")) {
                var summary = system.run("CYPHER 5 " + command).consume();
                assertTrue(
                        summary.notifications().stream()
                                .anyMatch(notification -> notification.code().contains("ImpossibleRevokeCommand")),
                        summary.notifications().toString());
            }
        }
    }

    @Test
    void failedMultiTargetChangesLeaveNoPartialPolicyOrEvidence(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var fixture = new Fixture(null, log)) {
            var system = fixture.system;
            system.run("CREATE ROLE workload").consume();
            system.run("CREATE USER worker SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                    .consume();
            var initial = eventIds(log);
            assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> system.run(
                            "GRANT ROLES workload, nonexistent TO worker")
                    .consume());
            assertEquals(
                    java.util.List.of("PUBLIC"),
                    system.run("SHOW USERS YIELD user, roles WHERE user = 'worker' RETURN roles")
                            .single()
                            .get("roles")
                            .asList());
            assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> system.run(
                            "GRANT MATCH {*} ON GRAPH neo4j TO workload, nonexistent")
                    .consume());
            assertTrue(system.run("SHOW ROLE workload PRIVILEGES").list().isEmpty());
            assertEquals(initial, eventIds(log));
        }
    }

    @Test
    void persistedCopiesMembershipsAndDeniesSurviveRestart(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path data,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs)
            throws Exception {
        var log = SecurityLogFile.in(logs);
        java.util.List<java.util.Map<String, Object>> privileges;
        java.util.List<java.util.Map<String, Object>> events;
        try (var fixture = new Fixture(data, log)) {
            fixture.system.run("CREATE ROLE durable AS COPY OF reader").consume();
            fixture.system.run("DENY MATCH {*} ON GRAPH neo4j TO durable").consume();
            fixture.userWithRoles("worker", "durable");
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Probe {value:42})").consume();
            }
            privileges = fixture.system
                    .run("SHOW ROLE durable PRIVILEGES YIELD * RETURN * ORDER BY action, access, graph, segment")
                    .list(org.neo4j.driver.Record::asMap);
            events = log.policyEvents();
        }
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                var worker = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("worker", "worker-password-123"));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    privileges,
                    system.run("SHOW ROLE durable PRIVILEGES YIELD * RETURN * ORDER BY action, access, graph, segment")
                            .list(org.neo4j.driver.Record::asMap));
            // A restart writes no policy event: the log still holds each committed change once.
            assertEquals(events, log.policyEvents());
            assertVisible(worker, 0);
            system.run("REVOKE DENY MATCH {*} ON GRAPH neo4j FROM durable").consume();
            assertVisible(worker, 1);
        }
    }

    @Test
    void membershipRemovalEvidenceRetainsBothStableEndpointsAcrossRenameDeletionAndRestart(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path data,
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs)
            throws Exception {
        var log = SecurityLogFile.in(logs);
        java.util.List<java.util.Map<String, Object>> events;
        try (var fixture = new Fixture(data, log)) {
            var system = fixture.system;
            for (String removal : java.util.List.of("revoke", "droprole", "dropuser")) {
                system.run("CREATE ROLE " + removal).consume();
                String roleId = targets(latestEvent(log)).get(0).toString();
                system.run("CREATE USER " + removal + " SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                        .consume();
                String userId = targets(latestEvent(log)).get(0).toString();
                system.run("GRANT ROLE " + removal + " TO " + removal).consume();
                system.run("RENAME ROLE " + removal + " TO " + removal + "_renamed")
                        .consume();
                system.run("RENAME USER " + removal + " TO " + removal + "_renamed")
                        .consume();
                String command =
                        switch (removal) {
                            case "revoke" -> "REVOKE ROLE revoke_renamed FROM revoke_renamed";
                            case "droprole" -> "DROP ROLE droprole_renamed";
                            default -> "DROP USER dropuser_renamed";
                        };
                system.run(command).consume();
                var event = latestEvent(log);
                assertTrue(((String) event.get("action")).contains("REVOKE_ROLE"));
                assertEquals(java.util.Set.of(userId, roleId), new java.util.HashSet<>(targets(event)));
            }
            events = log.policyEvents();
        }
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, true)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            // A restart writes no policy event: the log still holds each committed change once.
            assertEquals(events, log.policyEvents());
            assertEquals(
                    java.util.List.of("PUBLIC"),
                    system.run("SHOW USERS YIELD user, roles WHERE user = 'revoke_renamed' RETURN roles")
                            .single()
                            .get("roles")
                            .asList());
        }
    }

    /** The committed policy change the security log received last. */
    private static java.util.Map<String, Object> latestEvent(SecurityLogFile log) throws java.io.IOException {
        return SecurityLogFile.last(log.policyEvents());
    }

    private static java.util.List<?> targets(java.util.Map<String, Object> event) {
        return (java.util.List<?>) event.get("targets");
    }

    /** The identifiers of the committed policy changes in the security log, in the order written. */
    private static java.util.List<Object> eventIds(SecurityLogFile log) throws java.io.IOException {
        return log.policyEvents().stream().map(event -> event.get("eventId")).toList();
    }

    @Test
    void publicScopesAndBuiltinDefaultsRemainExplicitEditablePrivileges() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            assertEquals(4, system.run("SHOW ROLE PUBLIC PRIVILEGES").list().size());
            assertEquals(5, system.run("SHOW ROLE reader PRIVILEGES").list().size());
            assertEquals(6, system.run("SHOW ROLE editor PRIVILEGES").list().size());
            assertEquals(7, system.run("SHOW ROLE publisher PRIVILEGES").list().size());
            assertEquals(9, system.run("SHOW ROLE architect PRIVILEGES").list().size());
            assertEquals(14, system.run("SHOW ROLE admin PRIVILEGES").list().size());
            system.run("CREATE DATABASE elsewhere").consume();
            system.run("CREATE ROLE limited").consume();
            fixture.userWithRoles("worker", "limited");
            try (var worker = fixture.user("worker");
                    var home = worker.session(SessionConfig.forDatabase("neo4j"));
                    var other = worker.session(SessionConfig.forDatabase("elsewhere"))) {
                home.run("RETURN 1").consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> other.run("RETURN 1")
                        .consume());
                system.run("GRANT ACCESS ON DATABASE elsewhere TO limited").consume();
                other.run("RETURN 1").consume();
                system.run("DENY ACCESS ON DATABASE * TO limited").consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> home.run("RETURN 1")
                        .consume());
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> other.run("RETURN 1")
                        .consume());
                system.run("REVOKE DENY ACCESS ON DATABASE * FROM limited").consume();
                other.run("RETURN 1").consume();
                system.run("REVOKE GRANT ACCESS ON HOME DATABASE FROM PUBLIC").consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> home.run("RETURN 1")
                        .consume());
                system.run("GRANT ACCESS ON HOME DATABASE TO PUBLIC").consume();
                home.run("RETURN 1").consume();
                for (String command : java.util.List.of(
                        "DROP ROLE PUBLIC",
                        "RENAME ROLE PUBLIC TO renamed",
                        "CREATE OR REPLACE ROLE PUBLIC",
                        "REVOKE ROLE PUBLIC FROM worker"))
                    assertThrows(org.neo4j.driver.exceptions.Neo4jException.class, () -> system.run(command)
                            .consume());
            }
        }
    }

    @Test
    void scopedGraphSchemaAndProcedureRecordsRoundTripWithoutBroadening() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            system.run("CREATE ROLE scoped").consume();
            for (String command : java.util.List.of(
                    "GRANT TRAVERSE ON GRAPH neo4j NODES Allowed TO scoped",
                    "GRANT READ {value} ON GRAPH neo4j NODES Allowed TO scoped",
                    "DENY TRAVERSE ON GRAPH neo4j NODES Hidden TO scoped",
                    "GRANT CREATE INDEX ON HOME DATABASE TO scoped",
                    "GRANT EXECUTE PROCEDURE db.labels ON DBMS TO scoped",
                    "DENY EXECUTE BOOSTED PROCEDURE db.* ON DBMS TO scoped"))
                system.run(command).consume();
            var before = system.run(
                            "SHOW ROLE scoped PRIVILEGES YIELD * RETURN * ORDER BY action, access, graph, segment")
                    .list(org.neo4j.driver.Record::asMap);
            var commands = system.run("SHOW ROLE scoped PRIVILEGES AS COMMANDS").list();
            for (var command :
                    system.run("SHOW ROLE scoped PRIVILEGES AS REVOKE COMMANDS").list())
                system.run(command.get("command").asString()).consume();
            assertTrue(system.run("SHOW ROLE scoped PRIVILEGES").list().isEmpty());
            for (var command : commands)
                system.run(command.get("command").asString()).consume();
            assertEquals(
                    before,
                    system.run("SHOW ROLE scoped PRIVILEGES YIELD * RETURN * ORDER BY action, access, graph, segment")
                            .list(org.neo4j.driver.Record::asMap));
            fixture.userWithRoles("worker", "scoped");
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run(
                                "CREATE (:Allowed {value:1, secret:10}), (:Allowed:Hidden {value:2, secret:20}), (:Other {value:3})")
                        .consume();
            }
            try (var worker = fixture.user("worker");
                    var graph = worker.session(SessionConfig.forDatabase("neo4j"))) {
                var rows = graph.run("MATCH (n:Allowed) RETURN n.value AS value, n.secret AS secret")
                        .list();
                assertEquals(1, rows.size());
                assertEquals(1, rows.get(0).get("value").asInt());
                assertTrue(rows.get(0).get("secret").isNull());
            }
        }
    }

    @Test
    void oldPolicySchemaRefusesStartupWithoutGuessingRoles(@org.junit.jupiter.api.io.TempDir java.nio.file.Path data) {
        try (var fixture = new Fixture(data)) {
            org.dozerdb.security.PolicyStoreFault.inject(
                    fixture.server.databaseManagementService(), node -> node.setProperty("schema", 1));
        }
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.data_directory, data)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .build()) {
                fail("Old capability policies must not be interpreted as current privilege policies");
            }
        });
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) messages.append(cause.getMessage());
        assertTrue(messages.toString().contains("Unsupported DozerDB security policy schema"));
    }

    @Test
    void builtinDataSchemaAndNameRightsAreSeparateAndNamesNeverGrantAuthority() {
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Existing {value:0})").consume();
            }
            fixture.userWithRoles("editoruser", "editor");
            fixture.userWithRoles("publisheruser", "publisher");
            fixture.userWithRoles("architectuser", "architect");
            try (var editor = fixture.user("editoruser");
                    var graph = editor.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:Existing {value:1})").consume();
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> graph.run("CREATE (:NewEditorLabel)").consume());
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> graph.run(
                                "CREATE INDEX editorIndex FOR (n:Existing) ON (n.value)")
                        .consume());
            }
            try (var publisher = fixture.user("publisheruser");
                    var graph = publisher.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:NewPublisherLabel {newProperty:1})").consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> graph.run(
                                "CREATE INDEX publisherIndex FOR (n:Existing) ON (n.value)")
                        .consume());
            }
            try (var architect = fixture.user("architectuser");
                    var graph = architect.session(SessionConfig.forDatabase("neo4j"));
                    var admin = architect.session(SessionConfig.forDatabase("system"))) {
                graph.run("CREATE INDEX architectIndex FOR (n:Existing) ON (n.value)")
                        .consume();
                assertThrows(org.neo4j.driver.exceptions.ClientException.class, () -> admin.run("CREATE ROLE forbidden")
                        .consume());
            }
            system.run("CREATE ROLE recovery AS COPY OF admin").consume();
            system.run("GRANT ROLE recovery TO neo4j").consume();
            system.run("DROP ROLE admin").consume();
            system.run("CREATE ROLE admin").consume();
            fixture.userWithRoles("namedadmin", "admin");
            try (var named = fixture.user("namedadmin");
                    var session = named.session(SessionConfig.forDatabase("system"))) {
                assertThrows(
                        org.neo4j.driver.exceptions.ClientException.class,
                        () -> session.run("CREATE ROLE forbidden").consume());
            }
            assertEquals(0, system.run("SHOW ROLE admin PRIVILEGES").list().size());
        }
    }

    @Test
    void idempotentMembershipAndPrivilegeMutationsNotifyWithoutNewEvidence(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var fixture = new Fixture(null, log)) {
            var system = fixture.system;
            system.run("CREATE ROLE repeated").consume();
            fixture.userWithRoles("worker", "repeated");
            var before = eventIds(log);
            assertFalse(system.run("GRANT ROLE repeated TO worker")
                    .consume()
                    .notifications()
                    .isEmpty());
            assertEquals(before, eventIds(log));
            system.run("GRANT ACCESS ON HOME DATABASE TO repeated").consume();
            before = eventIds(log);
            assertFalse(system.run("GRANT ACCESS ON HOME DATABASE TO repeated")
                    .consume()
                    .notifications()
                    .isEmpty());
            assertEquals(before, eventIds(log));
            system.run("REVOKE GRANT ACCESS ON HOME DATABASE FROM repeated").consume();
            before = eventIds(log);
            assertFalse(system.run("REVOKE GRANT ACCESS ON HOME DATABASE FROM repeated")
                    .consume()
                    .notifications()
                    .isEmpty());
            assertEquals(before, eventIds(log));
        }
    }

    @Test
    void quotedAsteriskIdentifiersNeverBecomeWildcardAuthority() {
        try (var fixture = new Fixture()) {
            fixture.system.run("CREATE ROLE literal_scopes").consume();
            fixture.system
                    .run("GRANT TRAVERSE ON GRAPH neo4j NODES `*` TO literal_scopes")
                    .consume();
            fixture.system
                    .run("GRANT READ {`*`} ON GRAPH neo4j NODES `*` TO literal_scopes")
                    .consume();
            fixture.userWithRoles("literaluser", "literal_scopes");
            try (var graph = fixture.admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CREATE (:`*` {`*`:1, secret:9}), (:Other {`*`:2, secret:8})")
                        .consume();
            }
            try (var user = fixture.user("literaluser");
                    var graph = user.session(SessionConfig.forDatabase("neo4j"))) {
                var rows = graph.run("MATCH (n) RETURN n.`*` AS value, n.secret AS secret")
                        .list();
                assertEquals(1, rows.size());
                assertEquals(1, rows.get(0).get("value").asInt());
                assertTrue(rows.get(0).get("secret").isNull());
            }
            var commands = fixture.system
                    .run("SHOW ROLE literal_scopes PRIVILEGES AS COMMANDS")
                    .list();
            assertTrue(commands.stream()
                    .allMatch(row -> row.get("command").asString().contains("NODES `*`")));
            assertTrue(commands.stream()
                    .anyMatch(row -> row.get("command").asString().contains("{`*`}")));
        }
    }

    /**
     * A name that holds a backslash is rendered as Neo4j 5.26.35 renders it: each backslash becomes the Unicode
     * escape of U+005C, which the parser decodes once and does not decode again. A label made of {@code a}, a
     * backslash, {@code u0060} and {@code b} (the escape of a backtick) must replay as that label and must not end
     * its backticks early.
     */
    @Test
    void inspectionCommandsRenderABackslashSoThatTheCommandReplaysTheSameName() {
        String backslash = "\\";
        String label = "a" + backslash + "u0060b";
        String written = "`a" + backslash + "u005cu0060b`";
        try (var fixture = new Fixture()) {
            var system = fixture.system;
            system.run("CREATE ROLE escaped").consume();
            system.run("GRANT TRAVERSE ON GRAPH neo4j NODES " + written + " TO escaped")
                    .consume();
            var before = system.run("SHOW ROLE escaped PRIVILEGES YIELD segment RETURN segment")
                    .list(row -> row.get("segment").asString());
            assertEquals(java.util.List.of("NODE(" + label + ")"), before);
            var commands = system.run("SHOW ROLE escaped PRIVILEGES AS COMMANDS")
                    .list(row -> row.get("command").asString());
            assertEquals(
                    java.util.List.of("GRANT TRAVERSE ON GRAPH `neo4j` NODES " + written + " TO `escaped`"), commands);
            system.run("REVOKE TRAVERSE ON GRAPH neo4j NODES " + written + " FROM escaped")
                    .consume();
            for (var command : commands) system.run(command).consume();
            assertEquals(
                    before,
                    system.run("SHOW ROLE escaped PRIVILEGES YIELD segment RETURN segment")
                            .list(row -> row.get("segment").asString()));
        }
    }

    /**
     * Neo4j plans the create check in front of the drop check of CREATE OR REPLACE DATABASE; both must be
     * evaluated before the existing database is touched.
     */
    @Test
    void databaseReplacementRequiresCreateAndDropBeforeAnyEffect(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var fixture = new Fixture(null, log)) {
            var system = fixture.system;
            system.run("CREATE DATABASE kept").consume();
            system.run("CREATE ROLE droponly").consume();
            system.run("GRANT DROP DATABASE ON DBMS TO droponly").consume();
            fixture.userWithRoles("dropper", "droponly");
            system.run("CREATE ROLE nocreate").consume();
            system.run("DENY CREATE DATABASE ON DBMS TO nocreate").consume();
            fixture.userWithRoles("restricted", "admin, nocreate");
            java.util.function.Supplier<java.util.List<java.util.Map<String, Object>>> state = () -> system.run(
                            "SHOW DATABASES YIELD name, requestedStatus, creationTime WHERE name = 'kept' RETURN *")
                    .list(org.neo4j.driver.Record::asMap);
            var before = state.get();
            assertEquals(1, before.size());
            var events = eventIds(log);
            for (String name : java.util.List.of("dropper", "restricted"))
                try (var driver = fixture.user(name);
                        var session = driver.session(SessionConfig.forDatabase("system"))) {
                    var refusal = assertThrows(
                            org.neo4j.driver.exceptions.ClientException.class,
                            () -> session.run("CREATE OR REPLACE DATABASE kept").consume(),
                            name);
                    assertEquals("Neo.ClientError.Security.Forbidden", refusal.code(), name);
                    assertEquals(before, state.get(), name);
                }
            assertEquals(events, eventIds(log));
            // Positive controls: the drop-only role may drop, and the administrator may replace.
            system.run("CREATE DATABASE disposable").consume();
            try (var driver = fixture.user("dropper");
                    var session = driver.session(SessionConfig.forDatabase("system"))) {
                session.run("DROP DATABASE disposable").consume();
            }
            assertTrue(system.run("SHOW DATABASES YIELD name WHERE name = 'disposable' RETURN name")
                    .list()
                    .isEmpty());
            system.run("CREATE OR REPLACE DATABASE kept").consume();
            var after = state.get();
            assertEquals(1, after.size());
            assertNotEquals(before.get(0).get("creationTime"), after.get(0).get("creationTime"));
        }
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;
        final Session system;

        Fixture() {
            this(null);
        }

        Fixture(java.nio.file.Path data) {
            this(data, null);
        }

        Fixture(java.nio.file.Path data, SecurityLogFile log) {
            var builder = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.auth_enabled, true);
            if (data != null) builder.withConfig(GraphDatabaseSettings.data_directory, data);
            if (log != null) builder.withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration());
            server = builder.build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var initial = bootstrap.session(SessionConfig.forDatabase("system"))) {
                initial.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
            system = admin.session(SessionConfig.forDatabase("system"));
        }

        Driver user(String name) {
            return GraphDatabase.driver(server.boltURI(), AuthTokens.basic(name, "worker-password-123"));
        }

        void userWithRoles(String name, String roles) {
            system.run("CREATE USER " + name + " SET PASSWORD 'worker-password-123' CHANGE NOT REQUIRED")
                    .consume();
            system.run("GRANT ROLES " + roles + " TO " + name).consume();
        }

        @Override
        public void close() {
            system.close();
            admin.close();
            server.close();
        }
    }
}
