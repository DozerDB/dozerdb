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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.dozerdb.security.SecurityLogFile;
import org.dozerdb.security.SecurityMigration.Barrier;
import org.dozerdb.security.SecurityMigration.Phase;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.collection.Dependencies;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.configuration.connectors.BoltConnector;
import org.neo4j.configuration.ssl.SslPolicyConfig;
import org.neo4j.configuration.ssl.SslPolicyScope;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.dbms.database.ComponentVersion;
import org.neo4j.dbms.database.SystemGraphComponent;
import org.neo4j.dbms.systemgraph.SecurityGraphDbmsModel;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.AuthenticationException;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.graphdb.facade.ExternalDependencies;
import org.neo4j.graphdb.facade.GraphDatabaseDependencies;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder;

/**
 * An upgrade with an unchanged configuration keeps every existing account's access: the first start with enforced
 * roles on a store that has users but no roles makes each active account an administrator, which is the unrestricted
 * access the earlier release gave it. Legacy stores are produced by the real server with authentication disabled,
 * which is how an earlier release's system graph looks to this binary: native users without any role policy.
 */
class UpgradeKeepsAccessIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Legacy accounts and their native passwords, created through a real client on the legacy server. */
    private static final Map<String, String> LEGACY = new TreeMap<>(Map.of(
            "alice", "alice-kept-password-1",
            "bob", "bob-kept-password-1",
            "dave", "dave-kept-password-1",
            "erin", "erin-kept-password-1"));

    /** Active accounts, a suspended one (dave) and one that must change its password first (erin). */
    static void legacyStore(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"));
                var graph = legacy.session(SessionConfig.forDatabase("neo4j"))) {
            for (var user : LEGACY.entrySet())
                system.run(
                                "CREATE USER $name SET PASSWORD $password CHANGE "
                                        + (user.getKey().equals("erin") ? "REQUIRED" : "NOT REQUIRED")
                                        + (user.getKey().equals("dave") ? " SET STATUS SUSPENDED" : ""),
                                Map.of("name", user.getKey(), "password", user.getValue()))
                        .consume();
            graph.run("CREATE (:Legacy {value: 7})").consume();
        }
    }

    /** The upgraded server with the configuration an authentication-enabled installation already had. */
    private static Neo4j upgraded(Path data, SecurityLogFile log) {
        return DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
    }

    private static Driver login(Neo4j server, String user, String password) {
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic(user, password));
    }

    private static String code(Runnable action) {
        return assertThrows(Neo4jException.class, action::run).code();
    }

    private static HttpResponse<String> http(
            HttpClient client, URI base, String database, String user, String password, String statement)
            throws Exception {
        String body = JSON.writeValueAsString(Map.of("statements", List.of(Map.of("statement", statement))));
        return client.send(
                HttpRequest.newBuilder(base.resolve("db/" + database + "/tx/commit"))
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (user + ":" + password).getBytes(StandardCharsets.UTF_8)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** A successful HTTP statement: status 200 and an empty error list. */
    private static String ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(0, JSON.readTree(response.body()).get("errors").size(), response.body());
        return response.body();
    }

    /** Reads, writes and administration over Bolt and over HTTP, as every authenticated user had them before. */
    private static void assertFullAccess(Neo4j server, HttpClient client, String user, String password)
            throws Exception {
        try (var driver = login(server, user, password);
                var graph = driver.session(SessionConfig.forDatabase("neo4j"));
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    7L,
                    graph.run("MATCH (n:Legacy) RETURN n.value").single().get(0).asLong(),
                    user);
            graph.run("CREATE (:Written {by: $user, over: 'bolt'})", Map.of("user", user))
                    .consume();
            graph.run("CREATE INDEX " + user + "_bolt IF NOT EXISTS FOR (n:Written) ON (n.by)")
                    .consume();
            system.run("CREATE USER " + user + "bolt SET PASSWORD 'created-over-bolt-1' CHANGE NOT REQUIRED")
                    .consume();
            assertTrue(
                    system.run("SHOW USERS YIELD user RETURN collect(user)")
                            .single()
                            .get(0)
                            .asList()
                            .contains(user + "bolt"),
                    user);
            system.run("DROP USER " + user + "bolt").consume();
        }
        assertTrue(
                ok(http(client, server.httpURI(), "neo4j", user, password, "MATCH (n:Legacy) RETURN n.value"))
                        .contains("7"),
                user);
        ok(http(
                client,
                server.httpURI(),
                "neo4j",
                user,
                password,
                "CREATE (:Written {by: '" + user + "', over: 'http'})"));
        ok(http(
                client,
                server.httpURI(),
                "system",
                user,
                password,
                "CREATE USER " + user + "http SET PASSWORD 'created-over-http-1' CHANGE NOT REQUIRED"));
        assertTrue(
                ok(http(client, server.httpURI(), "system", user, password, "SHOW USERS YIELD user RETURN user"))
                        .contains(user + "http"),
                user);
        ok(http(client, server.httpURI(), "system", user, password, "DROP USER " + user + "http"));
    }

    @Test
    void everyExistingAccountKeepsItsAccessAfterAnUpgradeWithUnchangedConfiguration(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log);
                var client = HttpClient.newHttpClient()) {
            assertFullAccess(server, client, "alice", LEGACY.get("alice"));
            assertFullAccess(server, client, "bob", LEGACY.get("bob"));

            // A suspended account stays suspended, over both protocols.
            assertThrows(AuthenticationException.class, () -> {
                try (var dave = login(server, "dave", LEGACY.get("dave"))) {
                    dave.verifyConnectivity();
                }
            });
            assertEquals(
                    401,
                    http(client, server.httpURI(), "neo4j", "dave", LEGACY.get("dave"), "RETURN 1")
                            .statusCode());

            // A required password change stays required, and the account has its access once it is made.
            for (var pending :
                    Map.of("erin", LEGACY.get("erin"), "neo4j", "neo4j").entrySet()) {
                String user = pending.getKey();
                String changed = user + "-changed-password-1";
                try (var driver = login(server, user, pending.getValue())) {
                    assertEquals(
                            "Neo.ClientError.Security.CredentialsExpired",
                            code(() -> {
                                try (var graph = driver.session(SessionConfig.forDatabase("neo4j"))) {
                                    graph.run("MATCH (n:Legacy) RETURN n.value").consume();
                                }
                            }),
                            user);
                    try (var system = driver.session(SessionConfig.forDatabase("system"))) {
                        system.run(
                                        "ALTER CURRENT USER SET PASSWORD FROM $old TO $new",
                                        Map.of("old", pending.getValue(), "new", changed))
                                .consume();
                    }
                }
                assertFullAccess(server, client, user, changed);
            }
            for (var password : LEGACY.values()) assertFalse(log.text().contains(password));
        }
    }

    /** How many security log lines of {@code level} carry {@code action} for {@code account}. */
    private static long lines(SecurityLogFile log, String level, String action, String account) throws Exception {
        return log.lines().stream()
                .filter(line -> line.startsWith(level)
                        && line.contains("action=" + action + " ")
                        // The account ends the line, or the home database the entry is about follows it.
                        && (line.endsWith(" account=" + account)
                                || line.contains(" account=" + account + " homeDatabase=")))
                .count();
    }

    /** How many warnings of the operator's and debug logs name {@code account} as kept and not yet reviewed. */
    private static long warnings(SecurityLogFile log, String account) throws Exception {
        return log.debug()
                .lines()
                .filter(line ->
                        line.startsWith("WARN") && line.contains("kept the access of account '" + account + "'"))
                .count();
    }

    private static void system(Neo4j server, String user, String password, String... statements) {
        try (var driver = login(server, user, password);
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            for (var statement : statements) system.run(statement).consume();
        }
    }

    @Test
    void everyStartNamesEachKeptAdministratorUntilAnOperatorReviewsIt(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        var kept = List.of("alice", "bob", "erin", "neo4j");
        try (var server = upgraded(data, log)) {
            for (var account : kept) {
                assertEquals(1, lines(log, "INFO", "UPGRADE_GRANT_ADMIN", account), account);
                assertEquals(1, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", account), account);
                assertTrue(warnings(log, account) >= 1, account);
            }
            // A suspended account was given nothing, so there is nothing to review.
            assertEquals(0, lines(log, "INFO", "UPGRADE_GRANT_ADMIN", "dave"));
            assertEquals(0, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "dave"));
            assertEquals(0, warnings(log, "dave"));
            assertEquals(1, log.matching("action=UPGRADE_POLICY ").size());
        }
        long once = warnings(log, "alice");
        // Nothing was reviewed: the next start repeats every warning and grants nothing again.
        try (var server = upgraded(data, log)) {
            for (var account : kept) {
                assertEquals(1, lines(log, "INFO", "UPGRADE_GRANT_ADMIN", account), account);
                assertEquals(2, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", account), account);
                assertEquals(2 * once, warnings(log, account), account);
            }
            assertEquals(1, log.matching("action=UPGRADE_POLICY ").size());
            // Each standard review: narrowing an account, confirming one as it is, and dropping one.
            system(
                    server,
                    "alice",
                    LEGACY.get("alice"),
                    "REVOKE ROLE admin FROM bob",
                    "GRANT ROLE admin TO alice",
                    "DROP USER erin");
        }
        var reviewed = log.policyEvents().stream()
                .filter(event -> ((String) event.get("action")).contains("UPGRADE_ACCESS_REVIEWED"))
                .toList();
        // Each review is recorded with the command that made it; the confirmation changes nothing else.
        assertEquals(
                List.of(
                        "REVOKE_ROLE,UPGRADE_ACCESS_REVIEWED",
                        "UPGRADE_ACCESS_REVIEWED",
                        "DROP_USER,REVOKE_ROLE,UPGRADE_ACCESS_REVIEWED"),
                reviewed.stream().map(event -> event.get("action")).toList());
        for (var event : reviewed) assertEquals("alice", event.get("executingUser"));
        try (var server = upgraded(data, log)) {
            for (var account : List.of("alice", "bob", "erin")) {
                assertEquals(2, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", account), account);
                assertEquals(2 * once, warnings(log, account), account);
            }
            assertEquals(3, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "neo4j"));
            assertEquals(3 * once, warnings(log, "neo4j"));
            // The reviews took effect as the commands said: alice still administers, bob no longer does.
            assertEquals(
                    "Neo.ClientError.Security.Forbidden",
                    code(() -> system(server, "bob", LEGACY.get("bob"), "SHOW USERS")));
            system(server, "alice", LEGACY.get("alice"), "GRANT ROLE reader TO neo4j");
        }
        try (var server = upgraded(data, log)) {
            assertEquals(3, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "neo4j"));
            assertEquals(3 * once, warnings(log, "neo4j"));
            assertEquals(1, log.matching("action=UPGRADE_POLICY ").size());
        }
        for (var password : LEGACY.values()) assertFalse(log.text().contains(password));
    }

    /** How many warnings of the operator's and debug logs contain every part. */
    private static long warningsWith(SecurityLogFile log, String... parts) throws Exception {
        return log.debug()
                .lines()
                .filter(line ->
                        line.startsWith("WARN") && List.of(parts).stream().allMatch(line::contains))
                .count();
    }

    /**
     * An earlier release stored a suspension without enforcing it, so a suspended account may have been in use up
     * to the upgrade. It stays suspended, and the conversion says so once, by name, in the security log and in the
     * operator's log, with the command that re-enables it.
     */
    @Test
    void theUpgradeNamesEachAccountItKeepsSuspendedAndAnAdministratorCanReenableIt(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            assertEquals(1, lines(log, "WARN", "UPGRADE_SUSPENSION_ENFORCED", "dave"), log.text());
            var entry = log.matching("action=UPGRADE_SUSPENSION_ENFORCED ").get(0);
            assertTrue(entry.contains("outcome=IN_EFFECT"), entry);
            long named = warningsWith(log, "Account 'dave' is stored as suspended and stays suspended");
            assertTrue(named >= 1, log.debug());
            assertEquals(
                    named,
                    warningsWith(
                            log,
                            "Account 'dave' is stored as suspended and stays suspended",
                            "before 2.0.0",
                            "SET STATUS ACTIVE"));
            // Only the suspended account is named.
            assertEquals(1, log.matching("action=UPGRADE_SUSPENSION_ENFORCED ").size(), log.text());
            assertEquals(named, warningsWith(log, "is stored as suspended and stays suspended"));
            assertThrows(AuthenticationException.class, () -> {
                try (var dave = login(server, "dave", LEGACY.get("dave"))) {
                    dave.verifyConnectivity();
                }
            });
        }
        long once = warningsWith(log, "is stored as suspended and stays suspended");
        // The conversion said it; a later start converts nothing and does not repeat it.
        try (var server = upgraded(data, log)) {
            assertEquals(1, lines(log, "WARN", "UPGRADE_SUSPENSION_ENFORCED", "dave"), log.text());
            assertEquals(once, warningsWith(log, "is stored as suspended and stays suspended"));
            // The command the warning gives re-enables the account, which then has the PUBLIC role only.
            system(server, "alice", LEGACY.get("alice"), "ALTER USER dave SET STATUS ACTIVE");
            try (var dave = login(server, "dave", LEGACY.get("dave"));
                    var system = dave.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        List.of("PUBLIC"),
                        system.run("SHOW CURRENT USER YIELD roles RETURN roles")
                                .single()
                                .get(0)
                                .asList());
            }
        }
        for (var password : LEGACY.values()) assertFalse(log.text().contains(password));
    }

    /** The legacy store with a second database, which bob has as the home database an earlier release stored. */
    private static void legacyStoreWithAHomeDatabase(Path data) throws Exception {
        legacyStore(data);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE DATABASE sales").consume();
            WaitLimit.until(
                    "the legacy server has the sales database online",
                    () -> system.run(
                                    "SHOW DATABASES YIELD name, currentStatus WHERE name = 'sales' RETURN currentStatus")
                            .list(row -> row.get(0).asString())
                            .equals(List.of("online")));
            system.run("ALTER USER bob SET HOME DATABASE sales").consume();
        }
    }

    /** The database a session of {@code user} that names none opens, once the server serves it. */
    private static String sessionDatabase(Neo4j server, String user) throws Exception {
        var found = new String[1];
        try (var driver = login(server, user, LEGACY.get(user))) {
            WaitLimit.until("a session of " + user + " that names no database runs a query", () -> {
                try (var session = driver.session()) {
                    found[0] = session.run("CALL db.info() YIELD name RETURN name")
                            .single()
                            .get(0)
                            .asString();
                    return true;
                } catch (Neo4jException unavailable) {
                    found[0] = unavailable.code();
                    return false;
                }
            });
        }
        return found[0];
    }

    /**
     * An earlier release stored a home database without using it: a session that named no database opened the
     * default database. With enforced roles the stored home database takes effect, as in Neo4j, and the conversion
     * names each such account once in the security log and in the operator's log.
     */
    @Test
    void theUpgradeNamesEachAccountWhoseStoredHomeDatabaseNowTakesEffect(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStoreWithAHomeDatabase(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            assertEquals("sales", sessionDatabase(server, "bob"));
            assertEquals("neo4j", sessionDatabase(server, "alice"));
            assertEquals(1, lines(log, "WARN", "UPGRADE_HOME_DATABASE_APPLIED", "bob"), log.text());
            var entry = log.matching("action=UPGRADE_HOME_DATABASE_APPLIED ").get(0);
            assertTrue(entry.contains("outcome=IN_EFFECT") && entry.contains("homeDatabase=sales"), entry);
            long named =
                    warningsWith(log, "Account 'bob' has the stored home database 'sales', which now takes effect");
            assertTrue(named >= 1, log.debug());
            assertEquals(
                    named,
                    warningsWith(
                            log,
                            "Account 'bob' has the stored home database 'sales', which now takes effect",
                            "before 2.0.0",
                            "REMOVE HOME DATABASE"));
            // Only the account with a stored home database is named.
            assertEquals(
                    1, log.matching("action=UPGRADE_HOME_DATABASE_APPLIED ").size(), log.text());
            assertEquals(named, warningsWith(log, "has the stored home database"));
        }
        long once = warningsWith(log, "has the stored home database");
        try (var server = upgraded(data, log)) {
            assertEquals(1, lines(log, "WARN", "UPGRADE_HOME_DATABASE_APPLIED", "bob"), log.text());
            assertEquals(once, warningsWith(log, "has the stored home database"));
            assertEquals("sales", sessionDatabase(server, "bob"));
            // The command the warning gives restores the earlier behaviour.
            system(server, "alice", LEGACY.get("alice"), "ALTER USER bob REMOVE HOME DATABASE");
            assertEquals("neo4j", sessionDatabase(server, "bob"));
        }
    }

    /**
     * A stored home database that does not exist does not take effect until it is created: Neo4j 2026.10.2 accepts
     * the command with the notification "The home database provided does not currently exist in the DBMS. This
     * command will not take effect until this database is created." (Community source,
     * {@code NotificationCodeWithDescription.HOME_DATABASE_NOT_PRESENT}). A session that names no database opens
     * the default database meanwhile; the upgrade names the account all the same, because the home database
     * applies from the moment the database exists.
     */
    @Test
    void aStoredHomeDatabaseThatDoesNotExistLeavesTheDefaultDatabaseUntilItIsCreated(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var legacy = GraphDatabase.driver(server.boltURI(), AuthTokens.none());
                var system = legacy.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER USER bob SET HOME DATABASE notyet").consume();
        }
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            assertEquals("neo4j", sessionDatabase(server, "bob"));
            assertEquals(1, lines(log, "WARN", "UPGRADE_HOME_DATABASE_APPLIED", "bob"), log.text());
            assertTrue(
                    log.matching("action=UPGRADE_HOME_DATABASE_APPLIED ").get(0).contains("homeDatabase=notyet"),
                    log.text());
            system(server, "alice", LEGACY.get("alice"), "CREATE DATABASE notyet");
            WaitLimit.until(
                    "a session of bob that names no database opens the created home database",
                    () -> "notyet".equals(sessionDatabase(server, "bob")));
        }
    }

    /**
     * The fallback moves the session, not the privileges: a privilege on the home database still names the stored
     * home database. An account whose only access is the {@code PUBLIC} role's access to its home database is
     * therefore refused at the default database while its home database does not exist, and works in the home
     * database once that is created. Falling back the privileges too would hand the account the default database.
     */
    @Test
    void anAccountWithOnlyThePublicRoleIsRefusedAtTheDefaultDatabaseWhileItsHomeDatabaseDoesNotExist(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            system(
                    server,
                    "alice",
                    LEGACY.get("alice"),
                    "CREATE USER late SET PASSWORD 'late-created-password-1' CHANGE NOT REQUIRED"
                            + " SET HOME DATABASE notyet");
            try (var late = login(server, "late", "late-created-password-1")) {
                assertEquals("Neo.ClientError.Security.Forbidden", code(() -> {
                    try (var session = late.session()) {
                        session.run("RETURN 1").consume();
                    }
                }));
                system(server, "alice", LEGACY.get("alice"), "CREATE DATABASE notyet");
                WaitLimit.until("a session of late that names no database opens the created home database", () -> {
                    try (var session = late.session()) {
                        return "notyet"
                                .equals(session.run("CALL db.info() YIELD name RETURN name")
                                        .single()
                                        .get(0)
                                        .asString());
                    } catch (Neo4jException unavailable) {
                        return false;
                    }
                });
                // The default database stays closed to it: its access is to its home database only.
                assertEquals("Neo.ClientError.Security.Forbidden", code(() -> {
                    try (var session = late.session(SessionConfig.forDatabase("neo4j"))) {
                        session.run("RETURN 1").consume();
                    }
                }));
            }
        }
    }

    @Test
    void anAccountCreatedAfterTheUpgradeHasOnlyThePublicRole(@TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log);
                var client = HttpClient.newHttpClient()) {
            system(
                    server,
                    "alice",
                    LEGACY.get("alice"),
                    "CREATE USER late SET PASSWORD 'late-created-password-1' CHANGE NOT REQUIRED");
            try (var late = login(server, "late", "late-created-password-1");
                    var graph = late.session(SessionConfig.forDatabase("neo4j"));
                    var system = late.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        0L,
                        graph.run("MATCH (n:Legacy) RETURN count(n)")
                                .single()
                                .get(0)
                                .asLong());
                assertEquals(
                        "Neo.ClientError.Security.Forbidden",
                        code(() -> graph.run("CREATE (:Written)").consume()));
                assertEquals(
                        "Neo.ClientError.Security.Forbidden",
                        code(() -> system.run("SHOW USERS").consume()));
                assertEquals(
                        "Neo.ClientError.Security.Forbidden",
                        code(() -> system.run("GRANT ROLE admin TO late").consume()));
                // Nor can it review an account the upgrade kept: the refused command changes nothing.
                assertEquals(
                        "Neo.ClientError.Security.Forbidden",
                        code(() -> system.run("GRANT ROLE admin TO bob").consume()));
                assertEquals(
                        "Neo.ClientError.Security.Forbidden",
                        code(() -> system.run("REVOKE ROLE admin FROM bob").consume()));
                assertEquals(
                        List.of("PUBLIC"),
                        system.run("SHOW CURRENT USER YIELD roles RETURN roles")
                                .single()
                                .get(0)
                                .asList());
            }
            var written = http(client, server.httpURI(), "neo4j", "late", "late-created-password-1", "CREATE (:W)");
            assertTrue(written.body().contains("Security.Forbidden"), written.body());
            assertEquals(0, lines(log, "INFO", "UPGRADE_GRANT_ADMIN", "late"));
        }
        assertTrue(
                log.policyEvents().stream()
                        .noneMatch(event -> ((String) event.get("action")).contains("UPGRADE_ACCESS_REVIEWED")),
                log.text());
        // Nor is it listed for review at the next start, and bob, whom it could not review, still is.
        try (var server = upgraded(data, log)) {
            assertEquals(0, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "late"));
            assertEquals(0, warnings(log, "late"));
            assertEquals(2, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "bob"));
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
        }
    }

    private static String messages(Throwable failure) {
        var messages = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            messages.append(cause.getMessage()).append('\n');
        return messages.toString();
    }

    private static JsonNode report(Path data) throws Exception {
        return JSON.readTree(
                data.resolve("dbms").resolve("dozerdb-security-preflight.json").toFile());
    }

    private static Path planFile(Path data) {
        return data.resolve("dbms").resolve("dozerdb-security-migration.json");
    }

    private static List<String> memberships(Neo4j server, String user, String password) {
        try (var driver = login(server, user, password);
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            return system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role <> 'PUBLIC'"
                            + " RETURN role + '/' + member AS membership ORDER BY membership")
                    .list(row -> row.get("membership").asString());
        }
    }

    @Test
    void theHardenedProfileStillRefusesToStartWithoutAReviewedPlan(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStore(data);
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = DozerDbBuilders.newInProcessBuilder()
                    .withDisabledServer()
                    .withConfig(GraphDatabaseSettings.data_directory, data)
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .withConfig(DozerDbSettings.security_hardened, true)
                    .withConfig(GraphDatabaseSettings.routing_enabled, false)
                    .withConfig(BoltConnector.enable_discovery, false)
                    .withConfig(GraphDatabaseInternalSettings.enable_aura_profile, false)
                    .withConfig(BoltConnector.enabled, false)
                    .withConfig(GraphDatabaseSettings.allow_file_urls, false)
                    .build()) {
                fail("The hardened profile must not convert an installation without a reviewed plan");
            }
        });
        String message = messages(failure);
        assertTrue(message.contains("Explicit native user-to-role migration is required"), message);
        assertTrue(message.contains("dozerdb-security-migration.json"), message);
        // The refused start granted nothing: the report still shows the earlier release's unrestricted access.
        for (var identity : report(data).get("identities")) {
            assertEquals(0, identity.get("currentRoles").size(), identity.toString());
            assertEquals(
                    identity.get("suspended").asBoolean() ? "NONE_SUSPENDED" : "FULL",
                    identity.get("currentAuthority").asText());
        }
        // The same store, back in the default profile, keeps every account's access.
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
        }
    }

    /** The upgraded server with a deterministic interruption boundary around the first-start transaction. */
    private static Neo4j upgraded(Path data, Barrier barrier, Path logging) {
        return new DozerDbInProcessNeo4jBuilder() {
            @Override
            protected DatabaseManagementService createNeo(Config config, ExternalDependencies dependencies) {
                var extra = dependencies.dependencies() == null
                        ? new Dependencies()
                        : new Dependencies(dependencies.dependencies());
                extra.satisfyDependency(barrier);
                return super.createNeo(
                        config,
                        GraphDatabaseDependencies.newDependencies(dependencies).dependencies(extra));
            }
        }.withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logging)
                .build();
    }

    /** Persisted-state supplement: how many role policy records the store holds, read with authentication off. */
    private static long policyRecords(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var tx = server.databaseManagementService().database("system").beginTx()) {
            return tx.findNodes(Label.label("DozerSecurityPolicy")).stream().count()
                    + tx.findNodes(Label.label("DozerSecurityRole")).stream().count();
        }
    }

    /** Every kept account was granted once, however many starts and retries the log covers. */
    private static void assertKeptOnce(Neo4j server, SecurityLogFile log, int starts) throws Exception {
        assertEquals(
                List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                memberships(server, "alice", LEGACY.get("alice")));
        for (var account : List.of("alice", "bob", "erin", "neo4j")) {
            assertEquals(1, lines(log, "INFO", "UPGRADE_GRANT_ADMIN", account), account);
            assertEquals(starts, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", account), account);
        }
        assertEquals(1, log.matching("action=UPGRADE_POLICY ").size());
        assertThrows(AuthenticationException.class, () -> {
            try (var dave = login(server, "dave", LEGACY.get("dave"))) {
                dave.verifyConnectivity();
            }
        });
    }

    @Test
    void anInterruptedFirstStartGrantsNothingAndTheRetryGrantsOnce(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        var reached = new CopyOnWriteArrayList<Phase>();
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = upgraded(
                    data,
                    phase -> {
                        reached.add(phase);
                        throw new IllegalStateException("injected interruption at " + phase);
                    },
                    log.configuration())) {
                fail("An interrupted first start must not admit workloads");
            }
        });
        assertTrue(messages(failure).contains("injected interruption at STAGED"), messages(failure));
        assertEquals(List.of(Phase.STAGED), reached);
        assertEquals(0, policyRecords(data));
        assertEquals(List.of(), log.policyEvents());

        reached.clear();
        try (var server = upgraded(data, reached::add, log.configuration())) {
            assertEquals(List.of(Phase.STAGED, Phase.COMMITTED), reached);
            assertKeptOnce(server, log, 1);
        }
        reached.clear();
        try (var server = upgraded(data, reached::add, log.configuration())) {
            assertEquals(List.of(), reached);
            assertKeptOnce(server, log, 2);
        }
    }

    @Test
    void aFirstStartInterruptedAfterItsCommitIsNotRepeated(@TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        assertThrows(RuntimeException.class, () -> {
            try (var ignored = upgraded(
                    data,
                    phase -> {
                        if (phase == Phase.COMMITTED)
                            throw new IllegalStateException("injected interruption after commit");
                    },
                    log.configuration())) {
                fail("Startup was interrupted after the first-start commit");
            }
        });
        var reached = new CopyOnWriteArrayList<Phase>();
        for (int restart = 1; restart <= 2; restart++)
            try (var server = upgraded(data, reached::add, log.configuration())) {
                assertKeptOnce(server, log, restart);
            }
        assertEquals(List.of(), reached);
    }

    @Test
    void anAbruptProcessCrashBeforeTheFirstStartCommitsGrantsOnceOnRetry(@TempDir Path home) throws Exception {
        crashRecovery(home, Phase.STAGED, 73);
    }

    @Test
    void anAbruptProcessCrashAfterTheFirstStartCommitsRepeatsNothing(@TempDir Path home) throws Exception {
        crashRecovery(home, Phase.COMMITTED, 74);
    }

    private static void crashRecovery(Path home, Phase phase, int code) throws Exception {
        var data = home.resolve("data");
        legacyStore(data);
        // The child and the retries append to the same security log, as restarts of one installation do.
        var log = SecurityLogFile.in(home.resolve("logs"));
        var output = home.resolve("child.log");
        var child = new ProcessBuilder(WaitLimit.childJvm(
                        "-Xmx512m",
                        "--add-opens=java.base/java.nio=ALL-UNNAMED",
                        "-cp",
                        System.getProperty("java.class.path"),
                        CrashProcess.class.getName(),
                        data.toString(),
                        phase.name(),
                        Integer.toString(code),
                        log.configuration().toString()))
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            assertTrue(child.waitFor(3 * WaitLimit.SECONDS, TimeUnit.SECONDS), "Child did not reach " + phase);
            assertEquals(code, child.exitValue(), Files.readString(output));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
        var reached = new CopyOnWriteArrayList<Phase>();
        for (int restart = 1; restart <= 2; restart++)
            try (var server = upgraded(data, reached::add, log.configuration())) {
                assertKeptOnce(server, log, restart);
            }
        // Only a crash before the commit leaves the grant for the retry; it is then made exactly once.
        assertEquals(phase == Phase.STAGED ? List.of(Phase.STAGED, Phase.COMMITTED) : List.of(), reached);
    }

    /** Separate real DBMS process; halt skips shutdown and checkpoint hooks at the selected boundary. */
    public static final class CrashProcess {
        public static void main(String[] arguments) {
            var phase = Phase.valueOf(arguments[1]);
            int code = Integer.parseInt(arguments[2]);
            try (var ignored = upgraded(
                    Path.of(arguments[0]),
                    reached -> {
                        if (reached == phase) Runtime.getRuntime().halt(code);
                    },
                    Path.of(arguments[3]))) {
                Runtime.getRuntime().halt(3);
            }
        }
    }

    private static Map<String, Object> reviewedPlan(JsonNode report) {
        var identities = new LinkedHashMap<String, Object>();
        identities.put("alice", Map.of("roles", List.of("admin")));
        identities.put("bob", Map.of("roles", List.of("reader")));
        identities.put("dave", Map.of("disposition", "SUSPENDED"));
        identities.put("erin", Map.of("disposition", "PUBLIC_ONLY"));
        identities.put("neo4j", Map.of("disposition", "SUSPENDED"));
        var plan = new LinkedHashMap<String, Object>();
        plan.put("format", "dozerdb-security-migration/1");
        plan.put("installation", report.get("installation").asText());
        plan.put("inventory", report.get("inventory").asText());
        plan.put("recoveryAdministrator", "alice");
        plan.put("identities", identities);
        return plan;
    }

    @Test
    void aReviewedPlanNarrowsTheKeptAccessInOneStepInTheDefaultProfile(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
        }
        // The first start left a preflight report of what each account holds now, without credentials.
        var report = report(data);
        var identities = new TreeMap<String, JsonNode>();
        report.get("identities")
                .forEach(identity -> identities.put(identity.get("name").asText(), identity));
        assertEquals(new TreeSet<>(List.of("alice", "bob", "dave", "erin", "neo4j")), identities.keySet());
        for (var name : List.of("alice", "bob", "erin", "neo4j")) {
            assertEquals("ROLES", identities.get(name).get("currentAuthority").asText(), name);
            assertEquals(
                    "admin", identities.get(name).get("currentRoles").get(0).asText(), name);
            assertTrue(identities.get(name).get("keptByUpgradeUnreviewed").asBoolean(), name);
        }
        assertEquals(
                "NONE_SUSPENDED", identities.get("dave").get("currentAuthority").asText());
        assertEquals(0, identities.get("dave").get("currentRoles").size());
        assertFalse(identities.get("dave").get("keptByUpgradeUnreviewed").asBoolean());
        var text = Files.readString(data.resolve("dbms").resolve("dozerdb-security-preflight.json"));
        for (var password : LEGACY.values()) assertFalse(text.contains(password));
        assertFalse(text.contains("credentials"));

        // A plan that does not review every account is refused, and the kept access stays as it was.
        var incomplete = reviewedPlan(report);
        ((Map<?, ?>) incomplete.get("identities")).remove("bob");
        JSON.writeValue(planFile(data).toFile(), incomplete);
        var refused = assertThrows(RuntimeException.class, () -> {
            try (var ignored = upgraded(data, log)) {
                fail("A plan that is not acceptable must not be applied");
            }
        });
        assertTrue(messages(refused).contains("identity 'bob' has no disposition"), messages(refused));
        Files.delete(planFile(data));
        try (var server = upgraded(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
            // A role change after the report makes a plan written from that report stale.
            system(server, "alice", LEGACY.get("alice"), "GRANT ROLE editor TO bob");
        }
        JSON.writeValue(planFile(data).toFile(), reviewedPlan(report));
        var stale = assertThrows(RuntimeException.class, () -> {
            try (var ignored = upgraded(data, log)) {
                fail("A plan reviewed against earlier memberships must not be applied");
            }
        });
        assertTrue(messages(stale).contains("stale inventory"), messages(stale));

        // The refused start wrote the current report; a plan reviewed against it is applied exactly.
        long reminders = lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "alice");
        JSON.writeValue(planFile(data).toFile(), reviewedPlan(report(data)));
        for (int start = 0; start < 2; start++)
            try (var server = upgraded(data, log)) {
                assertEquals(List.of("admin/alice", "reader/bob"), memberships(server, "alice", LEGACY.get("alice")));
                assertEquals(
                        List.of(
                                "MIGRATE_USER",
                                "MIGRATE_USER",
                                "MIGRATE_USER",
                                "MIGRATE_USER",
                                "MIGRATE_USER",
                                "MIGRATE_POLICY"),
                        log.policyEvents().stream()
                                .map(event -> (String) event.get("action"))
                                .filter(action -> action.startsWith("MIGRATE"))
                                .toList());
                // The plan is the review of every account: no start names any of them again.
                assertEquals(reminders, lines(log, "WARN", "UPGRADE_ACCESS_UNREVIEWED", "alice"));
                try (var bob = login(server, "bob", LEGACY.get("bob"));
                        var graph = bob.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            7L,
                            graph.run("MATCH (n:Legacy) RETURN n.value")
                                    .single()
                                    .get(0)
                                    .asLong());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            code(() -> graph.run("CREATE (:Written)").consume()));
                }
                assertThrows(AuthenticationException.class, () -> {
                    try (var suspended = login(server, "neo4j", "neo4j")) {
                        suspended.verifyConnectivity();
                    }
                });
            }
    }

    @Test
    void storedPolicyFromAnotherEditionIsNotConvertedAutomaticallyInTheHardenedProfile(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        // Persisted-state supplement: a role record in Community's public security graph model, as a store carrying
        // another edition's stored policy would have it.
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var tx = server.databaseManagementService().database("system").beginTx()) {
            var role = tx.createNode(SecurityGraphDbmsModel.ROLE_LABEL);
            role.setProperty("name", "imported");
            tx.findNode(Label.label("User"), "name", "alice")
                    .createRelationshipTo(role, SecurityGraphDbmsModel.HAS_ROLE_TYPE);
            tx.commit();
        }
        var log = SecurityLogFile.in(logs);
        var failure = assertThrows(RuntimeException.class, () -> {
            try (var ignored = hardened(data, log)) {
                fail("Stored policy from another edition must not be replaced by a default grant");
            }
        });
        String message = messages(failure);
        assertTrue(message.contains("cannot be converted automatically"), message);
        assertTrue(message.contains("stored role and privilege policy"), message);
        assertEquals(1, report(data).get("incompatible").size());
        assertEquals(0, policyRecords(data));
        assertEquals(List.of(), log.policyEvents());
    }

    private static final String TAG = "tag-canary-73";
    private static final String LINK = "link-subject-canary-73";
    private static final String ROLE = "role-canary-73";
    private static final String RULE = "rule-canary-73";

    /**
     * Persisted-state supplement: security records in the shapes another edition stores in the system database (a
     * role with a member and a privilege, its privilege policy version, an authentication rule, a user tag and an
     * external authentication link), written next to the legacy accounts.
     */
    private static void storeStoredPolicyFromAnotherEdition(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var tx = server.databaseManagementService().database("system").beginTx()) {
            var alice = tx.findNode(Label.label("User"), "name", "alice");
            var role = tx.createNode(SecurityGraphDbmsModel.ROLE_LABEL);
            role.setProperty("name", ROLE);
            alice.createRelationshipTo(role, SecurityGraphDbmsModel.HAS_ROLE_TYPE);
            var privilege = tx.createNode(Label.label("Privilege"));
            privilege.setProperty("action", "read");
            role.createRelationshipTo(privilege, RelationshipType.withName("GRANTED"));
            try (var versions = tx.findNodes(SystemGraphComponent.VERSION_LABEL)) {
                versions.next().setProperty(ComponentVersion.SECURITY_PRIVILEGE_COMPONENT.name(), 9);
            }
            tx.createNode(SecurityGraphDbmsModel.AUTH_RULE_LABEL).setProperty("name", RULE);
            tx.findNode(Label.label("User"), "name", "bob")
                    .setProperty(SecurityGraphDbmsModel.USER_TAGS_PROPERTY, new String[] {TAG});
            var link = tx.createNode(SecurityGraphDbmsModel.AUTH_LABEL);
            link.setProperty(SecurityGraphDbmsModel.AUTH_PROVIDER_PROPERTY, "oidc-corporate");
            link.setProperty(SecurityGraphDbmsModel.AUTH_ID_PROPERTY, LINK);
            alice.createRelationshipTo(link, SecurityGraphDbmsModel.HAS_AUTH_TYPE);
            tx.commit();
        }
    }

    /** Persisted-state supplement: the other edition's records as the store holds them, read with authentication off. */
    private static Map<String, Object> storedPolicyFromAnotherEdition(Path data) {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .build();
                var tx = server.databaseManagementService().database("system").beginTx()) {
            var records = new TreeMap<String, Object>();
            records.put(
                    "roles",
                    tx.findNodes(SecurityGraphDbmsModel.ROLE_LABEL).stream()
                            .map(role -> role.getProperty("name") + ":"
                                    + role.getDegree(SecurityGraphDbmsModel.HAS_ROLE_TYPE) + ":" + role.getDegree())
                            .toList());
            records.put(
                    "privileges",
                    tx.findNodes(Label.label("Privilege")).stream().count());
            try (var versions = tx.findNodes(SystemGraphComponent.VERSION_LABEL)) {
                records.put(
                        "version",
                        versions.next().getProperty(ComponentVersion.SECURITY_PRIVILEGE_COMPONENT.name(), null));
            }
            records.put(
                    "rules",
                    tx.findNodes(SecurityGraphDbmsModel.AUTH_RULE_LABEL).stream()
                            .count());
            records.put("tags", List.of((String[]) tx.findNode(Label.label("User"), "name", "bob")
                    .getProperty(SecurityGraphDbmsModel.USER_TAGS_PROPERTY)));
            records.put(
                    "links",
                    tx.findNodes(SecurityGraphDbmsModel.AUTH_LABEL).stream()
                            .filter(auth -> !"native".equals(auth.getProperty("provider")))
                            .map(auth -> auth.getProperty("provider") + "/" + auth.getProperty("id") + "/"
                                    + auth.getSingleRelationship(
                                                    SecurityGraphDbmsModel.HAS_AUTH_TYPE,
                                                    org.neo4j.graphdb.Direction.INCOMING)
                                            .getStartNode()
                                            .getProperty("name"))
                            .toList());
            return records;
        }
    }

    @Test
    void storedPolicyFromAnotherEditionIsIgnoredAndEveryActiveAccountKeepsItsAccessByDefault(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        storeStoredPolicyFromAnotherEdition(data);
        var before = storedPolicyFromAnotherEdition(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log);
                var client = HttpClient.newHttpClient()) {
            // The records grant, deny and restrict nothing: each active account has the full access it had.
            assertFullAccess(server, client, "alice", LEGACY.get("alice"));
            assertFullAccess(server, client, "bob", LEGACY.get("bob"));
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
            assertThrows(AuthenticationException.class, () -> {
                try (var dave = login(server, "dave", LEGACY.get("dave"))) {
                    dave.verifyConnectivity();
                }
            });
        }
        // The start named what it ignored, by kind and count, and pointed to the migration plan.
        var warnings = log.debug()
                .lines()
                .filter(line -> line.startsWith("WARN") && line.contains("from another edition"))
                .toList();
        assertFalse(warnings.isEmpty(), log.debug());
        for (var warning : warnings) {
            for (var count : List.of(
                    "1 role record(s)",
                    "1 role membership(s)",
                    "1 privilege link(s) from role records",
                    "a stored privilege policy version",
                    "1 authentication rule(s)",
                    "1 tagged account(s)",
                    "1 external authentication link(s) stored before the security policy existed",
                    "ignores and leaves unchanged",
                    "dozerdb-security-migration.json")) assertTrue(warning.contains(count), warning);
        }
        var entries = log.matching("action=UPGRADE_IGNORED_STORED_POLICY ");
        assertEquals(1, entries.size(), log.text());
        assertTrue(entries.get(0).startsWith("WARN"), entries.get(0));
        var ignored = log.policyEvents().stream()
                .filter(event -> "UPGRADE_IGNORED_STORED_POLICY".equals(event.get("action")))
                .toList();
        assertEquals(
                List.of(
                        "roleRecords=1",
                        "roleMemberships=1",
                        "rolePrivilegeLinks=1",
                        "privilegePolicyVersion=1",
                        "authenticationRules=1",
                        "taggedAccounts=1",
                        "externalAuthLinks=1"),
                ignored.get(0).get("changes"));
        // Each start repeats it while the records remain; the records are never converted or deleted.
        try (var ignoredServer = upgraded(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(ignoredServer, "alice", LEGACY.get("alice")));
        }
        assertEquals(2, log.matching("action=UPGRADE_IGNORED_STORED_POLICY ").size());
        assertEquals(
                2 * warnings.size(),
                log.debug()
                        .lines()
                        .filter(line -> line.startsWith("WARN") && line.contains("from another edition"))
                        .count());
        assertEquals(before, storedPolicyFromAnotherEdition(data));
        // The report lists them as ignored, not as a reason to refuse.
        assertEquals(0, report(data).get("incompatible").size());
        assertEquals(4, report(data).get("ignoredFromAnotherEdition").size());
        // Kinds and counts only: no tag, link identifier, role name or password reaches a log.
        var json = Files.readString(logs.resolve("security.json"));
        for (var text : List.of(log.text(), log.debug(), json)) {
            assertFalse(text.contains(TAG));
            assertFalse(text.contains(LINK));
            assertFalse(text.contains(ROLE));
            assertFalse(text.contains(RULE));
            for (var password : LEGACY.values()) assertFalse(text.contains(password));
        }
    }

    /**
     * The hardened profile on the same store, with its own logs: Bolt with required TLS on the harness certificate is
     * its only client connector.
     */
    private static Neo4j hardened(Path data, SecurityLogFile log) {
        return DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.security_hardened, true)
                .withConfig(GraphDatabaseSettings.routing_enabled, false)
                .withConfig(BoltConnector.enable_discovery, false)
                .withConfig(GraphDatabaseInternalSettings.enable_aura_profile, false)
                .withConfig(BoltConnector.enabled, true)
                .withConfig(BoltConnector.encryption_level, BoltConnector.EncryptionLevel.REQUIRED)
                .withConfig(SslPolicyConfig.forScope(SslPolicyScope.BOLT).trust_expired, false)
                .withConfig(SslPolicyConfig.forScope(SslPolicyScope.HTTPS).trust_expired, false)
                .withConfig(GraphDatabaseSettings.allow_file_urls, false)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
    }

    private static String hardenedRefusal(Path data, SecurityLogFile log) {
        return messages(assertThrows(RuntimeException.class, () -> {
            try (var ignored = hardened(data, log)) {
                fail("The hardened profile must not start while accounts the upgrade kept are unreviewed");
            }
        }));
    }

    private static List<String> secureMemberships(Neo4j server, String user, String password) {
        try (var driver = GraphDatabase.driver(
                        server.boltURI().toString().replaceFirst("^bolt:", "bolt+ssc:"),
                        AuthTokens.basic(user, password));
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            return system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role <> 'PUBLIC'"
                            + " RETURN role + '/' + member AS membership ORDER BY membership")
                    .list(row -> row.get("membership").asString());
        }
    }

    @Test
    void theHardenedProfileRefusesAStoreWithUnreviewedKeptAccountsUntilEachIsReviewed(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var ignored = upgraded(data, log)) {
            // The default profile kept every active account's access.
        }
        long events = log.policyEvents().size();
        String message = hardenedRefusal(data, log);
        // The error names every unreviewed account and both ways out.
        for (var account : List.of("'alice'", "'bob'", "'erin'", "'neo4j'"))
            assertTrue(message.contains(account), message);
        assertFalse(message.contains("'dave'"), message);
        assertTrue(message.contains("dbms.security.hardened"), message);
        assertTrue(message.contains("dozerdb-security-migration.json"), message);
        assertTrue(message.contains("dozerdb-security-preflight.json"), message);
        assertTrue(message.contains("default profile"), message);
        assertTrue(message.contains("GRANT ROLE") && message.contains("REVOKE ROLE"), message);
        assertTrue(message.contains("DROP USER"), message);
        // The refused start changed nothing.
        assertEquals(events, log.policyEvents().size());
        try (var server = upgraded(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/bob", "admin/erin", "admin/neo4j"),
                    memberships(server, "alice", LEGACY.get("alice")));
            // Reviewing some accounts is not enough.
            system(
                    server,
                    "alice",
                    LEGACY.get("alice"),
                    "GRANT ROLE admin TO alice",
                    "REVOKE ROLE admin FROM bob",
                    "DROP USER erin");
        }
        message = hardenedRefusal(data, log);
        assertTrue(message.contains("'neo4j'"), message);
        for (var account : List.of("'alice'", "'bob'", "'erin'")) assertFalse(message.contains(account), message);
        try (var server = upgraded(data, log)) {
            system(server, "alice", LEGACY.get("alice"), "GRANT ROLE reader TO neo4j");
        }
        // Every account reviewed: the hardened profile starts, with the reviewed memberships and no reminder.
        long reminders = log.matching("action=UPGRADE_ACCESS_UNREVIEWED ").size();
        try (var server = hardened(data, log)) {
            assertEquals(
                    List.of("admin/alice", "admin/neo4j", "reader/neo4j"),
                    secureMemberships(server, "alice", LEGACY.get("alice")));
        }
        assertEquals(
                reminders, log.matching("action=UPGRADE_ACCESS_UNREVIEWED ").size());
    }

    @Test
    void theHardenedProfileAppliesAReviewedPlanToAStoreWithUnreviewedKeptAccounts(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log);
                var bob = login(server, "bob", LEGACY.get("bob"));
                var graph = bob.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE (:Written)").consume();
            graph.run("CREATE (:Written)").consume();
        }
        hardenedRefusal(data, log);
        // The refused start wrote the current report; a plan reviewed against it is the other way out.
        JSON.writeValue(planFile(data).toFile(), reviewedPlan(report(data)));
        for (int start = 0; start < 2; start++) {
            try (var server = hardened(data, log);
                    var bob = GraphDatabase.driver(
                            server.boltURI().toString().replaceFirst("^bolt:", "bolt+ssc:"),
                            AuthTokens.basic("bob", LEGACY.get("bob")));
                    var graph = bob.session(SessionConfig.forDatabase("neo4j"))) {
                var refusal = code(() -> graph.run("CREATE (:Written)").consume());
                assertEquals("Neo.ClientError.Security.Forbidden", refusal);
                assertEquals(
                        2L,
                        graph.run("MATCH (n:Written) RETURN count(n)")
                                .single()
                                .get(0)
                                .asLong());
                assertEquals(
                        List.of("admin/alice", "reader/bob"), secureMemberships(server, "alice", LEGACY.get("alice")));
            }
        }
        assertEquals(
                5,
                log.policyEvents().stream()
                        .filter(event -> "MIGRATE_USER".equals(event.get("action")))
                        .count());
    }

    /**
     * A reviewed plan may give a role to an account an earlier release stored as suspended. The account stays
     * suspended, and the warning that names it says which roles it holds instead of saying it has none.
     */
    @Test
    void aStoredSuspensionIsNamedWithTheRolesAReviewedPlanGaveTheAccount(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        hardenedRefusal(data, log);
        var plan = reviewedPlan(report(data));
        var identities = new LinkedHashMap<String, Object>();
        ((Map<?, ?>) plan.get("identities")).forEach((name, value) -> identities.put((String) name, value));
        identities.put("dave", Map.of("roles", List.of("reader")));
        plan.put("identities", identities);
        JSON.writeValue(planFile(data).toFile(), plan);
        try (var server = hardened(data, log)) {
            assertEquals(
                    List.of("admin/alice", "reader/bob", "reader/dave"),
                    secureMemberships(server, "alice", LEGACY.get("alice")));
            assertEquals(1, lines(log, "WARN", "UPGRADE_SUSPENSION_ENFORCED", "dave"), log.text());
            long named = warningsWith(log, "Account 'dave' is stored as suspended and stays suspended");
            assertTrue(named >= 1, log.debug());
            assertEquals(0, warningsWith(log, "Account 'dave'", "no role"), log.debug());
            assertEquals(
                    named,
                    warningsWith(
                            log,
                            "Account 'dave' is stored as suspended and stays suspended",
                            "holds the roles the migration plan gave it (reader)",
                            "SET STATUS ACTIVE"),
                    log.debug());
            assertEquals(0, warningsWith(log, "Account 'dave'", "GRANT ROLE"), log.debug());
        }
    }

    @Test
    void theHardenedProfileStartsOnAReviewedStoreThatStillHoldsAnotherEditionsRecords(
            @TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        storeStoredPolicyFromAnotherEdition(data);
        var before = storedPolicyFromAnotherEdition(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log)) {
            // Every account the upgrade kept is reviewed; no record of the other edition is touched.
            system(
                    server,
                    "alice",
                    LEGACY.get("alice"),
                    "GRANT ROLE admin TO alice",
                    "REVOKE ROLE admin FROM bob",
                    "GRANT ROLE admin TO erin",
                    "REVOKE ROLE admin FROM neo4j");
        }
        assertEquals(1, log.matching("action=UPGRADE_IGNORED_STORED_POLICY ").size(), log.text());
        long reminders = log.matching("action=UPGRADE_ACCESS_UNREVIEWED ").size();
        // The hardened profile serves the reviewed policy although the other edition's records remain.
        try (var server = hardened(data, log)) {
            assertEquals(List.of("admin/alice", "admin/erin"), secureMemberships(server, "alice", LEGACY.get("alice")));
        }
        assertEquals(
                reminders, log.matching("action=UPGRADE_ACCESS_UNREVIEWED ").size());
        // The records stay ignored and unchanged, and the hardened start names them again.
        var entries = log.matching("action=UPGRADE_IGNORED_STORED_POLICY ");
        assertEquals(2, entries.size(), log.text());
        for (var entry : entries) assertTrue(entry.startsWith("WARN"), entry);
        assertEquals(before, storedPolicyFromAnotherEdition(data));
    }

    @Test
    void reviewingKeptAccessEndsOnlyTheReviewedUsersLease(@TempDir Path data, @TempDir Path logs) throws Exception {
        legacyStore(data);
        var log = SecurityLogFile.in(logs);
        try (var server = upgraded(data, log);
                var alice = login(server, "alice", LEGACY.get("alice"));
                var bob = login(server, "bob", LEGACY.get("bob"));
                var reviewed = bob.session(SessionConfig.forDatabase("neo4j"));
                var control = alice.session(SessionConfig.forDatabase("neo4j"))) {
            reviewed.run("CREATE (:Reviewed)").consume();
            try (var before = reviewed.beginTransaction();
                    var unaffected = control.beginTransaction()) {
                before.run("CREATE (:Reviewed)").consume();
                unaffected.run("RETURN 1").consume();
                system(server, "alice", LEGACY.get("alice"), "GRANT ROLE admin TO bob");
                assertEquals(
                        "Neo.ClientError.Security.AuthorizationExpired",
                        code(() -> before.run("RETURN 1").consume()));
                assertEquals(
                        1,
                        unaffected
                                .run("MATCH (n:Reviewed) RETURN count(n)")
                                .single()
                                .get(0)
                                .asInt());
                unaffected.commit();
            }
            reviewed.run("CREATE (:Reviewed)").consume();
            system(server, "bob", LEGACY.get("bob"), "SHOW USERS");
            assertEquals(
                    2,
                    control.run("MATCH (n:Reviewed) RETURN count(n)")
                            .single()
                            .get(0)
                            .asInt());
            assertEquals(1, log.matching("action=UPGRADE_ACCESS_REVIEWED ").size());
        }
    }
}
