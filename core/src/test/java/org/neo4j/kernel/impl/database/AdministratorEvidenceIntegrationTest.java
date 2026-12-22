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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.dozerdb.security.SecurityLogFile;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;

/**
 * The administrator lockout guard and the security log entries of policy changes that no authenticated
 * administrator made: changes with authentication disabled and an initial password applied at a later start.
 */
class AdministratorEvidenceIntegrationTest {
    private static final String ADMIN = "admin-password-123";
    private static final String OTHER = "other-password-123";
    private static final String LOCKOUT = "no active native administrator";
    private static final Set<String> LOSING =
            Set.of("Neo.ClientError.Security.AuthorizationExpired", "Neo.TransientError.Transaction.Outdated");

    @Test
    void theSoleAdministratorCannotRemoveItsOwnAdministration(@TempDir Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = secured(null)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            for (var statement : List.of(
                    "DROP ROLE admin",
                    "DROP ROLE admin IF EXISTS",
                    "CREATE OR REPLACE ROLE admin",
                    "REVOKE ROLE admin FROM neo4j",
                    "REVOKE ALL DBMS PRIVILEGES ON DBMS FROM admin",
                    "REVOKE GRANT ALL DBMS PRIVILEGES ON DBMS FROM admin",
                    "DENY ALL DBMS PRIVILEGES ON DBMS TO admin",
                    "DENY PRIVILEGE MANAGEMENT ON DBMS TO admin",
                    "DENY ASSIGN PRIVILEGE ON DBMS TO admin",
                    "DENY REMOVE PRIVILEGE ON DBMS TO PUBLIC")) refused(system, statement);
            // Nothing was changed: the administrator still administers, and no refused change is logged as committed.
            system.run("CREATE ROLE kept").consume();
            assertEquals(
                    List.of("neo4j"),
                    system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role = 'admin' RETURN member")
                            .list(row -> row.get("member").asString()));
            assertTrue(log.policyEvents().stream().noneMatch(event -> ((String) event.get("action"))
                    .matches(".*(DROP_ROLE|REVOKE_ROLE|REMOVE_PRIVILEGE|DENY_PRIVILEGE).*")));
            // Every refusal is logged as such.
            assertEquals(
                    10,
                    log.actionEvents().stream()
                            .filter(event -> "REFUSED".equals(event.get("outcome"))
                                    && "LAST_ADMINISTRATOR".equals(event.get("reason")))
                            .count(),
                    log.text());
            // A restriction the administrator can lift again is not a lockout.
            system.run("DENY ROLE MANAGEMENT ON DBMS TO admin").consume();
            system.run("REVOKE DENY ROLE MANAGEMENT ON DBMS FROM admin").consume();
            // Renaming keeps the administrator and its rights.
            system.run("RENAME ROLE admin TO chief").consume();
            system.run("RENAME ROLE chief TO admin").consume();
        }
    }

    @Test
    void theLastAdministratorCannotBeSuspendedDroppedOrStrippedByAnotherUser() {
        try (var server = secured(null).build();
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE ROLE helpdesk").consume();
            system.run("GRANT USER MANAGEMENT ON DBMS TO helpdesk").consume();
            system.run("GRANT ROLE MANAGEMENT ON DBMS TO helpdesk").consume();
            system.run("CREATE USER desk SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                    .consume();
            system.run("GRANT ROLE helpdesk TO desk").consume();
            try (var desk = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("desk", OTHER));
                    var helpdesk = desk.session(SessionConfig.forDatabase("system"))) {
                refused(helpdesk, "ALTER USER neo4j SET STATUS SUSPENDED");
                refused(helpdesk, "DROP USER neo4j");
                refused(helpdesk, "DROP USER neo4j IF EXISTS");
                refused(helpdesk, "REVOKE ROLE admin FROM neo4j");
                refused(helpdesk, "DROP ROLE admin");
                // Replacing drops the account or the role and creates a new one without the administration.
                refused(
                        helpdesk,
                        "CREATE OR REPLACE USER neo4j SET PASSWORD 'replaced-password-123' CHANGE NOT REQUIRED");
                refused(helpdesk, "CREATE OR REPLACE ROLE admin");
                // Without its native password the account could no longer log in here.
                system.run("ALTER USER neo4j SET AUTH 'oidc-corp' {SET ID 'chief-subject'}")
                        .consume();
                refused(helpdesk, "ALTER USER neo4j REMOVE AUTH 'native'");
                // A rename leaves the same account in charge.
                helpdesk.run("RENAME USER neo4j TO chief").consume();
                helpdesk.run("RENAME USER chief TO neo4j").consume();
                // With a second administrator each of these is an ordinary change.
                system.run("CREATE USER second SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                        .consume();
                system.run("GRANT ROLE admin TO second").consume();
                helpdesk.run("ALTER USER second SET STATUS SUSPENDED").consume();
                refused(helpdesk, "DROP USER neo4j");
                helpdesk.run("ALTER USER second SET STATUS ACTIVE").consume();
                helpdesk.run("REVOKE ROLE admin FROM neo4j").consume();
                // Now `second` is the last one.
                refused(helpdesk, "DROP USER second");
                refused(helpdesk, "ALTER USER second SET STATUS SUSPENDED");
                helpdesk.run("GRANT ROLE admin TO neo4j").consume();
                helpdesk.run("DROP USER second").consume();
            }
            assertEquals(
                    List.of("neo4j"),
                    system.run("SHOW POPULATED ROLES WITH USERS YIELD role, member WHERE role = 'admin' RETURN member")
                            .list(row -> row.get("member").asString()));
        }
    }

    @Test
    void twoAdministratorsRemovingEachOtherAtOnceLeaveOneOfThem() throws Exception {
        try (var server = secured(null).build();
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER second SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                    .consume();
            system.run("GRANT ROLE admin TO second").consume();
            try (var other = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("second", OTHER));
                    var first = admin.session(SessionConfig.forDatabase("system"));
                    var second = other.session(SessionConfig.forDatabase("system"))) {
                // Each administrator suspends the other in its own open transaction; both commit at once.
                var byFirst = first.beginTransaction();
                var bySecond = second.beginTransaction();
                byFirst.run("ALTER USER second SET STATUS SUSPENDED").consume();
                bySecond.run("ALTER USER neo4j SET STATUS SUSPENDED").consume();
                var failures = commitTogether(byFirst, bySecond);
                byFirst.close();
                bySecond.close();
                assertEquals(1, failures.stream().filter(Objects::isNull).count(), failures.toString());
                lostTheRace(failures);
                var winner = failures.get(0) == null ? admin : other;
                try (var session = winner.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            1, suspended(session).size(), suspended(session).toString());
                    // Reactivated, the pair is two administrators again.
                    for (var user : suspended(session))
                        session.run("ALTER USER " + user + " SET STATUS ACTIVE").consume();
                }
            }
            // Two user managers, each removing one of the two administrators at the same moment.
            system.run("CREATE ROLE helpdesk").consume();
            system.run("GRANT USER MANAGEMENT ON DBMS TO helpdesk").consume();
            for (var desk : List.of("desk_one", "desk_two")) {
                system.run(
                                "CREATE USER " + desk + " SET PASSWORD $password CHANGE NOT REQUIRED",
                                Map.of("password", OTHER))
                        .consume();
                system.run("GRANT ROLE helpdesk TO " + desk).consume();
            }
            try (var one = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("desk_one", OTHER));
                    var two = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("desk_two", OTHER));
                    var sessionOne = one.session(SessionConfig.forDatabase("system"));
                    var sessionTwo = two.session(SessionConfig.forDatabase("system"))) {
                var suspendFirst = sessionOne.beginTransaction();
                var dropSecond = sessionTwo.beginTransaction();
                suspendFirst.run("ALTER USER neo4j SET STATUS SUSPENDED").consume();
                dropSecond.run("DROP USER second").consume();
                var failures = commitTogether(suspendFirst, dropSecond);
                suspendFirst.close();
                dropSecond.close();
                assertEquals(1, failures.stream().filter(Objects::isNull).count(), failures.toString());
                lostTheRace(failures);
                // The other change, tried again on its own, meets the check.
                if (failures.get(0) == null) refused(sessionTwo, "DROP USER second");
                else refused(sessionOne, "ALTER USER neo4j SET STATUS SUSPENDED");
            }
        }
    }

    @Test
    void aRefusedLockoutAttemptIsWrittenToTheSecurityLog(@TempDir Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var server = secured(null)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE ROLE helpdesk").consume();
            system.run("GRANT USER MANAGEMENT ON DBMS TO helpdesk").consume();
            system.run("CREATE USER desk SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                    .consume();
            system.run("GRANT ROLE helpdesk TO desk").consume();
            int committed = log.policyEvents().size();
            try (var desk = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("desk", OTHER));
                    var helpdesk = desk.session(SessionConfig.forDatabase("system"))) {
                refused(helpdesk, "DROP USER neo4j");
            }
            refused(system, "REVOKE ROLE admin FROM neo4j");
            // Written when refused, before the client is answered: no waiting, and no stored record to read.
            var rows = log.actionEvents().stream()
                    .filter(event -> "LAST_ADMINISTRATOR".equals(event.get("reason")))
                    .toList();
            assertEquals(2, rows.size(), rows.toString());
            var byDesk = rows.get(0);
            assertEquals("desk", byDesk.get("executingUser"));
            assertEquals("desk", byDesk.get("authenticatedUser"));
            assertEquals("native", byDesk.get("provider"));
            assertNotEquals("unknown", byDesk.get("principalId"));
            assertTrue(((String) byDesk.get("action")).contains("DROP_USER"), byDesk.toString());
            assertEquals("native-policy", byDesk.get("resource"));
            assertEquals("REFUSED", byDesk.get("outcome"));
            assertEquals("system", byDesk.get("database"));
            assertTrue(((String) byDesk.get("transactionId")).startsWith("system-transaction-"), byDesk.toString());
            var byAdministrator = rows.get(1);
            assertEquals("neo4j", byAdministrator.get("executingUser"));
            assertTrue(((String) byAdministrator.get("action")).contains("REVOKE_ROLE"), byAdministrator.toString());
            String line = log.await("[desk:desk]", "outcome=REFUSED", "reason=LAST_ADMINISTRATOR");
            assertTrue(line.startsWith("WARN "), line);
            // The refused changes were rolled back: they are no committed policy events.
            assertEquals(committed, log.policyEvents().size());
            assertFalse(log.text().contains(OTHER) || log.text().contains(ADMIN));
        }
    }

    @Test
    void usersNamedLikeTheLocalActorsAreAttributedAsThemselves(@TempDir Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        var names = List.of("authentication-disabled", "local-bootstrap", "local-migration", "in-process");
        try (var server = secured(null)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = administrator(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            for (var name : names) {
                system.run(
                                "CREATE USER `" + name + "` SET PASSWORD $password CHANGE NOT REQUIRED",
                                Map.of("password", OTHER))
                        .consume();
                system.run("GRANT ROLE admin TO `" + name + "`").consume();
                try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(name, OTHER));
                        var session = driver.session(SessionConfig.forDatabase("system"))) {
                    session.run("CREATE ROLE made_by_" + name.replace("-", "_")).consume();
                }
            }
            for (var name : names) {
                var rows = log.policyEvents().stream()
                        .filter(event -> name.equals(event.get("actor"))
                                && ((String) event.get("action")).contains("CREATE_ROLE"))
                        .toList();
                assertEquals(1, rows.size(), name + ": " + rows);
                assertEquals("native", rows.get(0).get("provider"), name + ": " + rows);
            }
        }
    }

    @Test
    void roleAdministrationWithoutAPolicyNamesTheAuthenticationSetting(@TempDir Path data) {
        try (var open = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .build();
                var driver = GraphDatabase.driver(open.boltURI(), AuthTokens.none());
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            for (var statement : List.of(
                    "CREATE ROLE without_authentication",
                    "DROP ROLE admin",
                    "GRANT ROLE admin TO neo4j",
                    "GRANT ALL DBMS PRIVILEGES ON DBMS TO admin",
                    "SHOW PRIVILEGES",
                    "SHOW ROLES",
                    "SHOW ROLES WITH USERS")) {
                var failure = assertThrows(
                        Neo4jException.class, () -> system.run(statement).consume(), statement);
                assertTrue(failure.code().startsWith("Neo.ClientError."), statement + ": " + failure.code());
                assertTrue(
                        failure.getMessage().contains("dbms.security.auth_enabled"),
                        statement + ": " + failure.getMessage());
            }
        }
    }

    @Test
    void policyChangesWithAuthenticationDisabledAreLoggedWithAStartupWarning(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        try (var server = secured(data).build();
                var admin = administrator(server)) {
            admin.verifyConnectivity();
        }
        var log = SecurityLogFile.in(logs);
        try (var open = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var driver = GraphDatabase.driver(open.boltURI(), AuthTokens.none());
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE ROLE recovered").consume();
            system.run("GRANT ALL DBMS PRIVILEGES ON DBMS TO recovered").consume();
            system.run(
                            "CREATE USER unauthenticated SET PASSWORD $password CHANGE NOT REQUIRED",
                            Map.of("password", OTHER))
                    .consume();
            system.run("GRANT ROLE recovered TO unauthenticated").consume();
            // Each change is in the security log when its statement returns, while authentication is disabled.
            var unauthenticated = log.policyEvents();
            assertEquals(4, unauthenticated.size(), unauthenticated.toString());
            var expected = List.of("CREATE_ROLE", "ASSIGN_PRIVILEGE", "CREATE_USER", "GRANT_ROLE");
            for (int index = 0; index < expected.size(); index++)
                assertTrue(
                        List.of(((String) unauthenticated.get(index).get("action")).split(","))
                                .contains(expected.get(index)),
                        unauthenticated.get(index).toString());
            long revision = 2;
            for (var event : unauthenticated) {
                assertEquals("authentication-disabled", event.get("actor"));
                assertEquals("authentication-disabled", event.get("provider"));
                assertEquals("COMMITTED", event.get("outcome"));
                assertTrue(((String) event.get("source")).startsWith("bolt"), event.toString());
                // The revisions go on from the two the secured start made.
                assertEquals(++revision, ((Number) event.get("policyRevision")).longValue());
            }
        }
        var security = log.text();
        assertTrue(security.contains("dbms.security.auth_enabled=false"), security);
        assertTrue(security.contains("[authentication-disabled]: action=CREATE_ROLE"), security);
        var debug = log.debug();
        assertTrue(
                debug.lines()
                        .anyMatch(line -> line.contains("WARN") && line.contains("dbms.security.auth_enabled=false")),
                debug);
        assertFalse(security.contains(OTHER) || debug.contains(OTHER));
        try (var server = secured(data).build();
                var admin = administrator(server)) {
            // The changes are in force, as they are in Neo4j after a recovery with authentication disabled.
            try (var recovered = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("unauthenticated", OTHER));
                    var session = recovered.session(SessionConfig.forDatabase("system"))) {
                session.run("CREATE ROLE made_by_recovered").consume();
            }
        }
    }

    /**
     * An installation that has only ever run with authentication disabled has no policy to count revisions in;
     * a client's user change there is logged all the same, with no revision.
     */
    @Test
    void aUserChangeWithAuthenticationDisabledIsLoggedBeforeAnyPolicyExists(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var open = DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.data_directory, data)
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var driver = GraphDatabase.driver(open.boltURI(), AuthTokens.none());
                var system = driver.session(SessionConfig.forDatabase("system"))) {
            // Start-up created the first user in process: that is no client's change.
            assertTrue(log.policyEvents().isEmpty(), log.text());
            system.run("CREATE USER early SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                    .consume();
            var events = log.policyEvents();
            assertEquals(1, events.size(), log.text());
            assertEquals("authentication-disabled", events.get(0).get("actor"));
            assertTrue(((String) events.get(0).get("action")).contains("CREATE_USER"), events.toString());
            assertEquals(-1, ((Number) events.get(0).get("policyRevision")).longValue());
            assertTrue(((String) events.get(0).get("source")).startsWith("bolt"), events.toString());
            assertFalse(log.text().contains(OTHER));
        }
    }

    @Test
    void anInitialPasswordAppliedAtALaterStartIsLogged(@TempDir Path data, @TempDir Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        // First start: the administrator keeps the default password and never logs in.
        try (var server = secured(data)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build()) {
            assertNotNull(server.defaultDatabaseService());
        }
        assertEquals(1, log.policyEvents().size(), log.text());
        initialPassword(data, ADMIN);
        try (var server = secured(data)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            var rows = log.policyEvents();
            assertEquals(2, rows.size(), rows.toString());
            var late = rows.get(1);
            assertEquals("local-bootstrap", late.get("actor"));
            assertEquals("local-bootstrap", late.get("provider"));
            assertTrue(((String) late.get("action")).contains("SET_PASSWORD"), late.toString());
            assertEquals(2, ((Number) late.get("policyRevision")).longValue());
            assertFalse(log.text().contains(ADMIN));
            log.await("[local-bootstrap]", "eventId=" + late.get("eventId"));
            // The account is usable under the logged revision.
            system.run("CREATE ROLE after_late_password").consume();
        }
        // A third start changes nothing and logs nothing.
        try (var server = secured(data)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build();
                var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN))) {
            admin.verifyConnectivity();
            assertEquals(
                    1,
                    log.policyEvents().stream()
                            .filter(event -> ((String) event.get("action")).contains("SET_PASSWORD"))
                            .count());
            assertEquals(3, log.policyEvents().size());
        }
    }

    @Test
    void neo4jAuthenticationCacheSettingsAreRefusedByName(@TempDir Path logs) throws Exception {
        var settings = Map.of(
                "dbms.security.auth_cache_ttl", "10m",
                "dbms.security.auth_cache_use_ttl", "false",
                "dbms.security.auth_cache_max_capacity", "10000");
        for (var setting : settings.entrySet())
            assertThatThrownBy(() -> {
                        try (var server = DozerDbBuilders.newInProcessBuilder()
                                .withDisabledServer()
                                .withConfig(declared(setting.getKey()), setting.getValue())
                                .build()) {}
                    })
                    .hasStackTraceContaining(setting.getKey())
                    .hasStackTraceContaining("DozerDB has no authentication cache");
        // Without strict validation Neo4j ignores a setting it does not know, with a warning; so does DozerDB.
        var builder = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.strict_config_validation, false)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, logging(logs));
        for (var setting : settings.entrySet())
            builder = builder.withConfig(declared(setting.getKey()), setting.getValue());
        try (var server = builder.build()) {
            assertNotNull(server.defaultDatabaseService());
        }
        var debug = Files.readString(logs.resolve("debug.log"));
        for (var name : settings.keySet())
            assertTrue(
                    debug.lines()
                            .anyMatch(line -> line.contains("WARN")
                                    && line.contains(name)
                                    && line.contains("DozerDB has no authentication cache")),
                    name + ": " + debug);
    }

    /** The setting as an operator's {@code neo4j.conf} names it, with its value as written there. */
    @SuppressWarnings("unchecked")
    private static org.neo4j.graphdb.config.Setting<String> declared(String name) {
        return (org.neo4j.graphdb.config.Setting<String>) (org.neo4j.graphdb.config.Setting<?>)
                org.neo4j.configuration.Config.defaults().getSetting(name);
    }

    private static void refused(Session session, String statement) {
        var failure =
                assertThrows(Neo4jException.class, () -> session.run(statement).consume(), statement);
        assertTrue(failure.code().startsWith("Neo.ClientError."), statement + ": " + failure.code());
        assertTrue(failure.getMessage().contains(LOCKOUT), statement + ": " + failure.getMessage());
    }

    /**
     * The change that lost the race never reaches the last-administrator check: the winning commit ends its
     * authorization, or holds the policy revision it was about to take.
     */
    private static void lostTheRace(List<Neo4jException> failures) {
        var lost = failures.stream().filter(Objects::nonNull).findFirst().orElseThrow();
        assertTrue(LOSING.contains(lost.code()), lost.code() + ": " + lost.getMessage());
        assertFalse(lost.getMessage().contains(LOCKOUT), lost.getMessage());
    }

    /** Commits the transactions at the same moment, each on its own thread: each one's failure, or null. */
    private static List<Neo4jException> commitTogether(org.neo4j.driver.Transaction... transactions) throws Exception {
        var start = new java.util.concurrent.CyclicBarrier(transactions.length);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(transactions.length);
        try {
            var pending = new java.util.ArrayList<java.util.concurrent.Future<Neo4jException>>();
            for (var transaction : transactions)
                pending.add(pool.submit(() -> {
                    start.await();
                    try {
                        transaction.commit();
                        return null;
                    } catch (Neo4jException failure) {
                        return failure;
                    }
                }));
            var failures = new java.util.ArrayList<Neo4jException>();
            for (var result : pending)
                failures.add(result.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
            return failures;
        } finally {
            pool.shutdownNow();
        }
    }

    private static List<String> suspended(Session system) {
        return system.run("SHOW USERS YIELD user, suspended WHERE suspended RETURN user ORDER BY user")
                .list(row -> row.get("user").asString());
    }

    private static Neo4jBuilder secured(Path data) {
        var builder = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true);
        return data == null ? builder : builder.withConfig(GraphDatabaseSettings.data_directory, data);
    }

    /** Logs in as the bootstrap administrator, replacing the default password on the first use of a store. */
    private static Driver administrator(Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
            session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN))
                    .consume();
        } catch (org.neo4j.driver.exceptions.AuthenticationException alreadyChanged) {
            // A later start of the same store.
        }
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN));
    }

    /** What {@code neo4j-admin dbms set-initial-password} writes: the initial user file. */
    private static void initialPassword(Path data, String password) throws Exception {
        var file = data.resolve("dbms").resolve("auth.ini");
        Files.deleteIfExists(file);
        try (var fileSystem = new org.neo4j.io.fs.DefaultFileSystemAbstraction()) {
            var repository = new org.neo4j.server.security.auth.FileUserRepository(
                    fileSystem,
                    file,
                    org.neo4j.logging.NullLogProvider.getInstance(),
                    org.neo4j.memory.EmptyMemoryTracker.INSTANCE);
            repository.start();
            repository.create(new org.neo4j.kernel.impl.security.User(
                    "neo4j",
                    null,
                    org.neo4j.server.security.SystemGraphCredential.createCredentialForPassword(
                            org.neo4j.string.UTF8.encode(password), new org.neo4j.server.security.SecureHasher()),
                    false,
                    false));
            repository.shutdown();
        }
    }

    /** A logging configuration that writes the debug log as a text file under {@code logs}. */
    private static Path logging(Path logs) throws Exception {
        return SecurityLogFile.in(logs).configuration();
    }
}
