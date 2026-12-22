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

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;
import org.neo4j.internal.kernel.api.connectioninfo.ClientConnectionInfo;
import org.neo4j.internal.kernel.api.exceptions.ProcedureException;
import org.neo4j.internal.kernel.api.procs.ProcedureCallContext;
import org.neo4j.internal.kernel.api.procs.QualifiedName;
import org.neo4j.kernel.api.KernelTransaction;
import org.neo4j.kernel.api.QueryLanguage;
import org.neo4j.kernel.api.exceptions.Status;
import org.neo4j.kernel.api.security.AuthManager;
import org.neo4j.kernel.api.security.AuthToken;
import org.neo4j.kernel.internal.GraphDatabaseAPI;
import org.neo4j.memory.EmptyMemoryTracker;
import org.neo4j.values.AnyValue;
import org.neo4j.values.storable.Values;
import org.neo4j.values.virtual.VirtualValues;

/**
 * What the security log records, read from the log file after real Bolt clients acted: Neo4j's own entries
 * (logins, administration commands) and DozerDB's (committed policy changes, administrator procedures, schema and
 * database administration, refusals). Nothing is stored besides the log, so no client can use up a store and
 * stop administration.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityLogCoverageIntegrationTest {
    private static final String ADMIN = "admin-password-123";
    private static final String OTHER = "other-password-123";
    private static final String LITERAL = "literal-password-456";
    private static final String NOT_FOUND = "No connection found with this id";

    private Neo4j server;
    private Driver admin;
    private SecurityLogFile log;

    @BeforeAll
    void start(@TempDir Path directory) throws Exception {
        log = SecurityLogFile.in(directory.resolve("logs"));
        server = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
            session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN))
                    .consume();
        }
        admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN));
        system("CREATE USER reader SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER));
    }

    @AfterAll
    void stop() {
        if (admin != null) admin.close();
        if (server != null) server.close();
    }

    @Test
    void neo4jsOwnInformationLinesReachTheSecurityLogAndItsDebugLinesDoNot(@TempDir Path directory) throws Exception {
        // The server of this class started on an empty store, so Neo4j created the initial user and said so.
        var created = log.matching("CREATE USER neo4j PASSWORD ****** CHANGE REQUIRED");
        assertEquals(1, created.size(), log.text());
        assertTrue(created.get(0).startsWith("INFO"), created.get(0));
        // It is Neo4j's line for the command; the committed change has its own entry, as for every command.
        assertEquals(1, log.matching("[local-bootstrap", "action=BOOTSTRAP").size(), log.text());

        // Neo4j's debug lines name every user a client asks for, existing or not; they stay out at any level.
        var verbose = SecurityLogFile.in(directory.resolve("verbose"), "DEBUG");
        try (var other = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, verbose.configuration())
                .build()) {
            try (var refused =
                    GraphDatabase.driver(other.boltURI(), AuthTokens.basic("lookup-ghost", "wrong-pass-1"))) {
                assertThrows(Neo4jException.class, refused::verifyConnectivity);
            }
            try (var known = GraphDatabase.driver(other.boltURI(), AuthTokens.basic("neo4j", "wrong-pass-1"))) {
                assertThrows(Neo4jException.class, known::verifyConnectivity);
            }
            assertEquals(
                    1, verbose.matching("CREATE USER neo4j PASSWORD ******").size(), verbose.text());
            assertTrue(verbose.matching("Looking up user").isEmpty(), verbose.text());
            assertTrue(verbose.matching("not found").isEmpty(), verbose.text());
            assertTrue(verbose.lines().stream().noneMatch(line -> line.startsWith("DEBUG")), verbose.text());
        }
    }

    @Test
    void loginsAreLogged() throws Exception {
        try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("reader", "wrong-password-000"))) {
            assertThrows(Neo4jException.class, driver::verifyConnectivity);
        }
        try (var driver = reader()) {
            driver.verifyConnectivity();
        }
        log.await("action=AUTHENTICATION_FAILURE", "attemptedUser=reader");
        log.await("[reader:reader]", "action=AUTHENTICATION_SUCCESS");
        assertFalse(log.text().contains("wrong-password-000") || log.text().contains(OTHER));
    }

    @Test
    void administrationCommandsAreLoggedAsNeo4jWritesThem() throws Exception {
        system("CREATE USER janedoe SET PASSWORD '" + LITERAL + "' CHANGE REQUIRED", Map.of());
        system("CREATE ROLE custom", Map.of());
        system("GRANT ROLE custom TO janedoe", Map.of());
        system("GRANT TRAVERSE ON GRAPH * NODES A, B TO custom", Map.of());
        system("ALTER USER janedoe SET PASSWORD $password", Map.of("password", LITERAL + "-next"));
        system("DROP USER janedoe", Map.of());
        system("CREATE DATABASE logged IF NOT EXISTS", Map.of());
        // The command line: the user, then the statement with every password literal replaced.
        String created = log.await("command", line -> line.contains("[neo4j]: CREATE USER janedoe SET PASSWORD"));
        assertTrue(created.startsWith("INFO "), created);
        assertTrue(created.contains("'******'") && created.contains("CHANGE REQUIRED"), created);
        log.await("command", line -> line.contains("[neo4j]: CREATE ROLE custom"));
        log.await("command", line -> line.contains("[neo4j]: GRANT ROLE custom TO janedoe"));
        log.await("command", line -> line.contains("[neo4j]: GRANT TRAVERSE ON GRAPH * NODES A, B"));
        log.await("command", line -> line.contains("[neo4j]: ALTER USER janedoe SET PASSWORD $password"));
        log.await("command", line -> line.contains("[neo4j]: DROP USER janedoe"));
        log.await("command", line -> line.contains("[neo4j]: CREATE DATABASE logged IF NOT EXISTS"));
        // The committed change, with its policy revision and stable identifiers.
        log.await("[neo4j]: action=", "CREATE_USER", "outcome=COMMITTED", "policyRevision=");
        log.await("[neo4j]: action=", "GRANT_ROLE", "outcome=COMMITTED");
        log.await("[neo4j]: action=", "DROP_USER", "outcome=COMMITTED");
        assertFalse(log.text().contains(LITERAL), "a password reached the security log");
        // Written once, at commit: nothing is replayed.
        assertFalse(log.text().contains("replay="), log.text());
    }

    @Test
    void aCommandThatIsDeniedIsLoggedWithItsDenial() throws Exception {
        try (var driver = reader();
                var session = driver.session(SessionConfig.forDatabase("system"))) {
            assertThrows(Neo4jException.class, () -> session.run("CREATE ROLE forbidden")
                    .consume());
        }
        log.await("command", line -> line.contains("[reader]: CREATE ROLE forbidden"));
        log.await("[reader:reader]", "action=AUTHORIZATION_DENIED");
        assertTrue(log.matching("action=", "CREATE_ROLE", "forbidden").isEmpty(), log.text());
    }

    @Test
    void aRefusedRemovalOfTheLastAdministratorIsLogged() throws Exception {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            var refused = assertThrows(Neo4jException.class, () -> session.run("REVOKE ROLE admin FROM neo4j")
                    .consume());
            assertTrue(refused.getMessage().contains("no active native administrator"), refused.getMessage());
        }
        String line = log.await("outcome=REFUSED", "reason=LAST_ADMINISTRATOR");
        assertTrue(line.startsWith("WARN "), line);
        assertTrue(line.contains("[neo4j:neo4j]") && line.contains("REVOKE_ROLE"), line);
        assertTrue(line.contains("resource=native-policy"), line);
    }

    @Test
    void administratorProceduresAreLoggedAndOrdinaryOnesAreNot() throws Exception {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            session.run("CALL dbms.listConfig('server.bolt.enabled')").consume();
            session.run("CALL dbms.components()").consume();
            session.run("CALL dbms.queryJmx('java.lang:type=Runtime')").consume();
            session.run("CALL dbms.showCurrentUser()").consume();
        }
        log.await("[neo4j:neo4j]", "action=dbms.listConfig", "resource=procedure:dbms.listConfig", "outcome=COMPLETED");
        for (String ordinary : List.of("dbms.components", "dbms.queryJmx", "dbms.showCurrentUser"))
            assertTrue(log.matching("action=" + ordinary).isEmpty(), ordinary + " was logged:\n" + log.text());
    }

    @Test
    void schemaChangesAndDatabaseAdministrationAreLogged() throws Exception {
        try (var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("CREATE INDEX logged_index FOR (n:Logged) ON (n.value)").consume();
            session.run("CREATE CONSTRAINT logged_unique FOR (n:Logged) REQUIRE n.key IS UNIQUE")
                    .consume();
            session.run("DROP INDEX logged_index").consume();
        }
        system("CREATE DATABASE administered", Map.of());
        system("STOP DATABASE administered", Map.of());
        system("DROP DATABASE administered", Map.of());
        log.await("[neo4j:neo4j]", "action=SCHEMA_CHANGE", "resource=create-index:logged_index", "outcome=COMMITTED");
        log.await("action=SCHEMA_CHANGE", "create-constraint:logged_unique", "outcome=COMMITTED");
        log.await("action=SCHEMA_CHANGE", "resource=drop-index:logged_index", "outcome=COMMITTED");
        log.await("[neo4j:neo4j]", "action=DATABASE_ADMINISTRATION", "administered:", "outcome=COMMITTED");
        log.await("command", line -> line.contains("[neo4j]: STOP DATABASE administered"));
        log.await("command", line -> line.contains("[neo4j]: DROP DATABASE administered"));
    }

    /** An administrator who may only stop and start a database, and cannot read the system graph, is logged too. */
    @Test
    void lifecycleAdministrationWithoutSystemGraphReadNamesTheDatabase() throws Exception {
        system("CREATE DATABASE lifecyclelogged", Map.of());
        system("CREATE ROLE lifecycle_only", Map.of());
        system("GRANT STOP ON DATABASE lifecyclelogged TO lifecycle_only", Map.of());
        system("GRANT START ON DATABASE lifecyclelogged TO lifecycle_only", Map.of());
        system("CREATE USER lifecycler SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER));
        system("GRANT ROLE lifecycle_only TO lifecycler", Map.of());
        try (var lifecycler = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("lifecycler", OTHER));
                var session = lifecycler.session(SessionConfig.forDatabase("system"))) {
            session.run("STOP DATABASE lifecyclelogged").consume();
            session.run("START DATABASE lifecyclelogged").consume();
        }
        log.await("command", line -> line.contains("[lifecycler]: START DATABASE lifecyclelogged"));
        log.await("[lifecycler:lifecycler]", "action=DATABASE_ADMINISTRATION", "lifecyclelogged:status");
        assertEquals(
                2,
                log.matching("[lifecycler:lifecycler]", "action=DATABASE_ADMINISTRATION", "lifecyclelogged:status")
                        .size(),
                "STOP and START each name the database:\n" + log.text());
        assertEquals(
                2,
                log.matching("[lifecycler:lifecycler]", "action=DATABASE_ADMINISTRATION", "outcome=COMMITTED")
                        .size(),
                log.text());
    }

    @Test
    void terminatingAnotherUsersTransactionIsLogged() throws Exception {
        system("GRANT ROLE publisher TO reader", Map.of());
        try (var driver = reader();
                var session = driver.session(SessionConfig.forDatabase("neo4j"));
                var open = session.beginTransaction()) {
            open.run("CREATE (:Open)").consume();
            String id;
            try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
                id = system.run("SHOW TRANSACTIONS YIELD transactionId, username WHERE username = 'reader'"
                                + " RETURN transactionId")
                        .single()
                        .get(0)
                        .asString();
                system.run("TERMINATE TRANSACTIONS $id", Map.of("id", id)).consume();
            }
            log.await("[neo4j:neo4j]", "action=TERMINATE_TRANSACTIONS", "resource=" + id, "outcome=COMPLETED");
            assertThrows(Neo4jException.class, open::commit);
        } finally {
            system("REVOKE ROLE publisher FROM reader", Map.of());
        }
    }

    /** The host terminates before the rest of the query runs, so a query that fails afterwards has its line. */
    @Test
    void aTerminationWhoseQueryFailsAfterwardsIsLoggedAsFailed() throws Exception {
        try (var driver = reader();
                var session = driver.session(SessionConfig.forDatabase("neo4j"));
                var open = session.beginTransaction()) {
            open.run("MATCH (n) RETURN count(n)").consume();
            var ids = readerTransactions();
            assertEquals(1, ids.size(), ids.toString());
            String id = ids.get(0);
            try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertThrows(Neo4jException.class, () -> system.run(
                                "TERMINATE TRANSACTIONS $id YIELD transactionId RETURN 1 / $zero AS failed",
                                Map.of("id", id, "zero", 0))
                        .consume());
            }
            String line =
                    log.await("[neo4j:neo4j]", "action=TERMINATE_TRANSACTIONS", "resource=" + id + " outcome=FAILED");
            assertTrue(line.startsWith("WARN ") && line.contains("reason=EFFECTS_POSSIBLE"), line);
            assertThrows(Neo4jException.class, open::commit);
        }
    }

    /**
     * The host parses every ID before it terminates anything, so a request with a malformed ID terminates nothing
     * and has no line.
     */
    @Test
    void aRequestWithAMalformedIdTerminatesNothingAndHasNoLine() throws Exception {
        try (var driver = reader();
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            String spared;
            try (var open = session.beginTransaction()) {
                open.run("MATCH (n) RETURN count(n)").consume();
                var ids = readerTransactions();
                assertEquals(1, ids.size(), ids.toString());
                spared = ids.get(0);
                try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
                    assertThrows(Neo4jException.class, () -> system.run(
                                    "TERMINATE TRANSACTIONS $ids", Map.of("ids", List.of(spared, "bad")))
                            .consume());
                }
                open.commit();
            }
            // A later termination's line is written after any line of the refused request.
            try (var open = session.beginTransaction()) {
                open.run("MATCH (n) RETURN count(n)").consume();
                String later = readerTransactions().get(0);
                try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
                    system.run("TERMINATE TRANSACTIONS $id", Map.of("id", later))
                            .consume();
                }
                log.await("action=TERMINATE_TRANSACTIONS", "resource=" + later + " outcome=COMPLETED");
                assertThrows(Neo4jException.class, open::commit);
            }
            for (var event : log.actionEvents())
                if ("TERMINATE_TRANSACTIONS".equals(event.get("action")))
                    assertFalse(
                            List.of(((String) event.get("resource")).split(",")).contains(spared), event.toString());
        }
    }

    /** Every target of a large request is named, in lines short enough that none is cut. */
    @Test
    void terminatingManyTransactionsNamesEveryTargetInLinesThatAreNotCut() throws Exception {
        int count = 60;
        var sessions = new ArrayList<Session>();
        var transactions = new ArrayList<Transaction>();
        try (var driver = reader()) {
            try {
                for (int i = 0; i < count; i++) {
                    var session = driver.session(SessionConfig.forDatabase("neo4j"));
                    sessions.add(session);
                    var open = session.beginTransaction();
                    transactions.add(open);
                    open.run("MATCH (n) RETURN count(n)").consume();
                }
                var ids = readerTransactions();
                assertEquals(count, ids.size());
                try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            count,
                            system.run("TERMINATE TRANSACTIONS $ids", Map.of("ids", ids))
                                    .list()
                                    .size());
                }
                var events = log.awaitActions("every target named", written -> terminatedNames(written)
                        .containsAll(ids));
                for (var event : events)
                    if ("TERMINATE_TRANSACTIONS".equals(event.get("action")))
                        assertFalse(((String) event.get("resource")).contains("[truncated]"), event.toString());
            } finally {
                for (var open : transactions)
                    try {
                        open.close();
                    } catch (RuntimeException terminated) {
                        // The transaction was terminated.
                    }
                for (var session : sessions) session.close();
            }
        }
    }

    /**
     * A database that is offline since start-up has no transactions; naming a target there leaves the line of
     * every other target in place.
     */
    @Test
    void aTargetOnAnOfflineDatabaseDoesNotHideTheOtherTargets(@TempDir Path data, @TempDir Path logs) throws Exception {
        var restartedLog = SecurityLogFile.in(logs);
        try (var first = server(data, restartedLog);
                var bootstrap = GraphDatabase.driver(first.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
            session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN))
                    .consume();
            try (var owner = GraphDatabase.driver(first.boltURI(), AuthTokens.basic("neo4j", ADMIN));
                    var system = owner.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER reader SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER))
                        .consume();
                system.run("CREATE DATABASE parked").consume();
                system.run("STOP DATABASE parked").consume();
            }
        }
        try (var restarted = server(data, restartedLog);
                var owner = GraphDatabase.driver(restarted.boltURI(), AuthTokens.basic("neo4j", ADMIN));
                var other = GraphDatabase.driver(restarted.boltURI(), AuthTokens.basic("reader", OTHER));
                var session = other.session(SessionConfig.forDatabase("neo4j"));
                var open = session.beginTransaction();
                var system = owner.session(SessionConfig.forDatabase("neo4j"))) {
            open.run("MATCH (n) RETURN count(n)").consume();
            String id = system.run("SHOW TRANSACTIONS YIELD transactionId, username WHERE username = 'reader'"
                            + " RETURN transactionId")
                    .single()
                    .get(0)
                    .asString();
            system.run("TERMINATE TRANSACTIONS $ids", Map.of("ids", List.of("parked-transaction-1", id)))
                    .consume();
            restartedLog.await(
                    "[neo4j:neo4j]", "action=TERMINATE_TRANSACTIONS", "resource=" + id + " outcome=COMPLETED");
            assertThrows(Neo4jException.class, open::commit);
        }
    }

    /**
     * A database whose start failed keeps its dependencies but has no transaction registry, so looking up a
     * target there throws, after the host has terminated the targets on a database it read first: those have a
     * failed line, and the target that could not be looked up has its own entry.
     */
    @Test
    void aTargetOnADatabaseWhoseStartFailedIsNamedAsUnresolved(@TempDir Path data, @TempDir Path logs)
            throws Exception {
        var failedLog = SecurityLogFile.in(logs);
        try (var dbms = server(data, failedLog)) {
            try (var bootstrap = GraphDatabase.driver(dbms.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var session = bootstrap.session(SessionConfig.forDatabase("system"))) {
                session.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN))
                        .consume();
            }
            try (var owner = GraphDatabase.driver(dbms.boltURI(), AuthTokens.basic("neo4j", ADMIN))) {
                try (var system = owner.session(SessionConfig.forDatabase("system"))) {
                    system.run(
                                    "CREATE USER reader SET PASSWORD $password CHANGE NOT REQUIRED",
                                    Map.of("password", OTHER))
                            .consume();
                    system.run("CREATE DATABASE parked").consume();
                    system.run("STOP DATABASE parked").consume();
                    // Store files gone while the transaction logs remain: the next start fails its store check.
                    deleteRecursively(data.resolve("databases").resolve("parked"));
                    try {
                        system.run("START DATABASE parked").consume();
                    } catch (Neo4jException failedToStart) {
                        // The start is expected to fail.
                    }
                    String status = system.run("SHOW DATABASE parked YIELD currentStatus")
                            .single()
                            .get(0)
                            .asString();
                    assertNotEquals("online", status);
                }
                try (var other = GraphDatabase.driver(dbms.boltURI(), AuthTokens.basic("reader", OTHER));
                        var session = other.session(SessionConfig.forDatabase("neo4j"));
                        var open = session.beginTransaction();
                        var system = owner.session(SessionConfig.forDatabase("neo4j"))) {
                    open.run("MATCH (n) RETURN count(n)").consume();
                    String id = system.run("SHOW TRANSACTIONS YIELD transactionId, username WHERE username = 'reader'"
                                    + " RETURN transactionId")
                            .single()
                            .get(0)
                            .asString();
                    String unresolved = "parked-transaction-1";
                    assertThrows(Neo4jException.class, () -> system.run(
                                    "TERMINATE TRANSACTIONS $ids", Map.of("ids", List.of(id, unresolved)))
                            .consume());
                    var events = failedLog.awaitActions(
                            id + " failed and " + unresolved + " unresolved",
                            written -> hasTermination(written, id, "EFFECTS_POSSIBLE")
                                    && hasTermination(written, unresolved, "TARGETS_UNRESOLVED"));
                    assertEquals(
                            2,
                            events.stream()
                                    .filter(event -> "TERMINATE_TRANSACTIONS".equals(event.get("action")))
                                    .count(),
                            events.toString());
                    String line =
                            failedLog.await("action=TERMINATE_TRANSACTIONS", "resource=" + id + " outcome=FAILED");
                    assertTrue(line.startsWith("WARN "), line);
                    assertThrows(Neo4jException.class, open::commit);
                }
            }
        }
    }

    private static Set<String> terminatedNames(List<Map<String, Object>> events) {
        var named = new HashSet<String>();
        for (var event : events)
            if ("TERMINATE_TRANSACTIONS".equals(event.get("action")))
                named.addAll(List.of(((String) event.get("resource")).split(",")));
        return named;
    }

    private static boolean hasTermination(List<Map<String, Object>> events, String resource, String reason) {
        return events.stream()
                .anyMatch(event -> "TERMINATE_TRANSACTIONS".equals(event.get("action"))
                        && resource.equals(event.get("resource"))
                        && "FAILED".equals(event.get("outcome"))
                        && reason.equals(event.get("reason")));
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static Neo4j server(Path data, SecurityLogFile log) {
        return DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.data_directory, data)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
    }

    private List<String> readerTransactions() {
        try (var system = admin.session(SessionConfig.forDatabase("neo4j"))) {
            return system.run("SHOW TRANSACTIONS YIELD transactionId, username WHERE username = 'reader'"
                            + " RETURN transactionId")
                    .list(row -> row.get(0).asString());
        }
    }

    /**
     * A user with only the PUBLIC role calls procedures more often than any store of records ever held, and
     * administration goes on: indexes, databases, runtime configuration and metrics.
     */
    @Test
    void aPublicUserCallingProceduresCanNeverBlockAdministration() throws Exception {
        int calls = 6000;
        try (var driver = reader();
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            assertEquals(
                    List.of("PUBLIC"),
                    session.run("SHOW CURRENT USER YIELD roles RETURN roles")
                            .single()
                            .get(0)
                            .asList());
            long answered = session.run(
                            "UNWIND range(1, $calls) AS i CALL dbms.queryJmx('java.lang:type=Runtime') YIELD name"
                                    + " RETURN count(*) AS answered",
                            Map.of("calls", calls))
                    .single()
                    .get("answered")
                    .asLong();
            assertEquals(calls, answered);
            for (int i = 0; i < 200; i++) {
                session.run("CALL dbms.showCurrentUser()").consume();
                session.run("CALL db.labels()").consume();
            }
        }
        try (var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("CREATE INDEX after_flood FOR (n:Flood) ON (n.value)").consume();
            session.run("CALL db.labels()").consume();
            session.run("CALL dbms.queryJmx('java.lang:type=Runtime')").consume();
        }
        system("CREATE DATABASE afterflood", Map.of());
        system("CALL dbms.listConfig('server.bolt.enabled')", Map.of());
        system("CREATE ROLE afterflood", Map.of());
        log.await("action=SCHEMA_CHANGE", "create-index:after_flood");
        assertTrue(log.matching("action=dbms.queryJmx").isEmpty(), "the flood reached the security log");
    }

    /** A change that names more than a line holds is cut, and says so. */
    @Test
    void aLineThatCannotHoldEveryNameIsMarkedAsTruncated() throws Exception {
        try (var session = admin.session(SessionConfig.forDatabase("neo4j"));
                var transaction = session.beginTransaction()) {
            for (int i = 0; i < 30; i++)
                transaction
                        .run("CREATE INDEX an_index_with_a_long_name_to_fill_the_security_log_line_" + i
                                + " FOR (n:Long" + i + ") ON (n.value)")
                        .consume();
            transaction.commit();
        }
        String line = log.await("action=SCHEMA_CHANGE", "an_index_with_a_long_name_to_fill_the_security_log_line_0");
        assertTrue(line.contains("[truncated] outcome=COMMITTED"), line);
    }

    @Test
    void anAdministratorClosingAnotherUsersConnectionIsLogged() throws Exception {
        try (var driver = reader()) {
            String id = newConnection("reader", driver);
            assertEquals(List.of("Connection found"), closeConnections(admin, "dbms.killConnection($ids[0])", id));
            String line = log.await(
                    "[neo4j:neo4j]",
                    "action=TERMINATE_CONNECTION",
                    "resource=connection:" + id + ",user:reader ",
                    "outcome=COMPLETED");
            assertTrue(line.startsWith("INFO "), line);
            assertEquals(
                    1,
                    log.matching("action=TERMINATE_CONNECTION", "connection:" + id + ",")
                            .size(),
                    log.text());
        }
    }

    @Test
    void closingSeveralConnectionsLogsEachOneOfAnotherUserThatWasClosed() throws Exception {
        try (var first = reader();
                var second = reader()) {
            String one = newConnection("reader", first);
            String two = newConnection("reader", second);
            assertEquals(
                    List.of("Connection found", "No connection found with this id", "Connection found"),
                    closeConnections(admin, "dbms.killConnections($ids)", one, "bolt-0-unknown", two));
            for (String id : List.of(one, two))
                log.await(
                        "[neo4j:neo4j]",
                        "action=TERMINATE_CONNECTION",
                        "resource=connection:" + id + ",user:reader ",
                        "outcome=COMPLETED");
            assertTrue(log.matching("bolt-0-unknown").isEmpty(), log.text());
        }
    }

    @Test
    void aConnectionClosedAheadOfTheRowsTheClientReadIsLogged() throws Exception {
        try (var first = reader();
                var second = reader()) {
            String one = newConnection("reader", first);
            String two = newConnection("reader", second);
            var config = SessionConfig.builder()
                    .withDatabase("system")
                    .withFetchSize(1)
                    .build();
            try (var session = admin.session(config);
                    var transaction = session.beginTransaction()) {
                var rows = transaction.run(
                        "CALL dbms.killConnections($ids) YIELD message RETURN message",
                        Map.of("ids", List.of(one, two)));
                // One row read, then the client gives up on the rest.
                assertEquals("Connection found", rows.next().get(0).asString());
                transaction.rollback();
            }
            // The server closed both connections all the same.
            awaitClosed("reader", one, two);
            for (String id : List.of(one, two))
                log.await(
                        "[neo4j:neo4j]",
                        "action=TERMINATE_CONNECTION",
                        "resource=connection:" + id + ",user:reader ",
                        "outcome=COMPLETED");
        }
    }

    @Test
    void aKernelCallerThatStopsReadingStillHasALineForEveryConnectionClosed() throws Exception {
        try (var first = reader();
                var second = reader()) {
            String one = newConnection("reader", first);
            String two = newConnection("reader", second);
            var api = (GraphDatabaseAPI) server.defaultDatabaseService();
            var login = api.getDependencyResolver()
                    .resolveDependency(AuthManager.class)
                    .login(AuthToken.newBasicAuthToken("neo4j", ADMIN), ClientConnectionInfo.EMBEDDED_CONNECTION);
            try (var transaction = api.beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                var kernel = transaction.kernelTransaction();
                var procedures = kernel.procedures();
                int id = procedures
                        .procedureGet(new QualifiedName("dbms", "killConnections"), QueryLanguage.CYPHER_5)
                        .id();
                var context = new ProcedureCallContext(id, false, "neo4j", false, "", EmptyMemoryTracker.INSTANCE);
                var ids = VirtualValues.list(Values.stringValue(one), Values.stringValue(two));
                try (var statement = kernel.acquireStatement();
                        var rows = procedures.procedureCallDbms(id, new AnyValue[] {ids}, context)) {
                    assertTrue(rows.hasNext());
                    assertEquals(Values.stringValue("Connection found"), rows.next()[2]);
                    // Asking for more closes the second connection; the caller then stops reading.
                    assertTrue(rows.hasNext());
                }
                transaction.rollback();
            }
            awaitClosed("reader", one, two);
            for (String closed : List.of(one, two))
                log.await(
                        "[neo4j:neo4j]",
                        "action=TERMINATE_CONNECTION",
                        "resource=connection:" + closed + ",user:reader ",
                        "outcome=COMPLETED");
        }
    }

    @Test
    void closingAConnectionThatHasNoUserNameIsLoggedWithAnUnknownUser() throws Exception {
        var before = userlessConnections();
        try (var socket = connectionWithoutLogon()) {
            var added = new ArrayList<>(userlessConnections());
            added.removeAll(before);
            assertEquals(1, added.size(), added.toString());
            String id = added.get(0);
            assertEquals(List.of("Connection found"), closeConnections(admin, "dbms.killConnection($ids[0])", id));
            log.await(
                    "[neo4j:neo4j]",
                    "action=TERMINATE_CONNECTION",
                    "resource=connection:" + id + ",user:unknown ",
                    "outcome=COMPLETED");
        }
    }

    @Test
    void aUserClosingItsOwnConnectionHasNoLine() throws Exception {
        try (var first = reader();
                var second = reader()) {
            String marker = newConnection("reader", first);
            String own = newConnection("reader", second);
            assertEquals(List.of("Connection found"), closeConnections(first, "dbms.killConnection($ids[0])", own));
            // A later close of another user's connection: once its line is there, any line for the first is too.
            assertEquals(List.of("Connection found"), closeConnections(admin, "dbms.killConnection($ids[0])", marker));
            log.await("action=TERMINATE_CONNECTION", "resource=connection:" + marker + ",user:reader ");
            assertTrue(log.matching("connection:" + own + ",").isEmpty(), log.text());
        }
    }

    @Test
    void aRefusedCloseOfAnotherUsersConnectionAnswersThatNoConnectionWasFound() throws Exception {
        system("CREATE USER closer SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER));
        try (var target = reader();
                var closer = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("closer", OTHER))) {
            String id = newConnection("reader", target);
            int denials = denials("closer");
            // Neo4j 5.26 refuses with an error that names the connection's user; the answer here is the one for an
            // ID that names no connection, as in later Neo4j versions.
            assertEquals(List.of(List.of(id, "n/a", NOT_FOUND)), closeRows(closer, "dbms.killConnection($ids[0])", id));
            awaitDenials("closer", denials + 1);
            // An ID that names no connection has the same answer and no denial: the denial above is the refusal.
            assertEquals(
                    List.of(List.of("bolt-0-unknown", "n/a", NOT_FOUND)),
                    closeRows(closer, "dbms.killConnection($ids[0])", "bolt-0-unknown"));
            endMarker("closer-end");
            assertEquals(denials + 1, denials("closer"), log.text());
            assertTrue(log.matching("connection:" + id + ",").isEmpty(), log.text());
            // The connection was left open: its user still works on it.
            assertTrue(connections("reader").contains(id));
        } finally {
            system("DROP USER closer", Map.of());
        }
    }

    @Test
    void aRefusedIdInAListIsAnsweredAsNotFoundAndTheOtherIdsAreStillClosedInOrder() throws Exception {
        system("CREATE USER lister SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER));
        try (var target = reader();
                var first = lister();
                var second = lister();
                var caller = lister()) {
            String other = newConnection("reader", target);
            String own = newConnection("lister", first);
            String later = newConnection("lister", second);
            int denials = denials("lister");
            assertEquals(
                    List.of(
                            List.of(own, "lister", "Connection found"),
                            List.of(other, "n/a", NOT_FOUND),
                            List.of("bolt-0-unknown", "n/a", NOT_FOUND),
                            List.of(other, "n/a", NOT_FOUND),
                            List.of(later, "lister", "Connection found")),
                    closeRows(caller, "dbms.killConnections($ids)", own, other, "bolt-0-unknown", other, later));
            // The refused ID is named twice: two refusals, each answered and logged.
            awaitDenials("lister", denials + 2);
            // The caller's own connections were closed, before and after the refused one; the other user's stays.
            awaitClosed("lister", own, later);
            assertTrue(connections("reader").contains(other));
            // An administrator closing it afterwards has the one line for it; the caller's own closes have none.
            assertEquals(List.of("Connection found"), closeConnections(admin, "dbms.killConnection($ids[0])", other));
            log.await(
                    "[neo4j:neo4j]",
                    "action=TERMINATE_CONNECTION",
                    "resource=connection:" + other + ",user:reader ",
                    "outcome=COMPLETED");
            assertEquals(
                    1,
                    log.matching("action=TERMINATE_CONNECTION", "connection:" + other + ",")
                            .size(),
                    log.text());
            assertTrue(log.matching("connection:" + own + ",").isEmpty(), log.text());
            assertTrue(log.matching("connection:" + later + ",").isEmpty(), log.text());
        } finally {
            system("DROP USER lister", Map.of());
        }
    }

    @Test
    void aFailureOtherThanARefusalReachesTheClientUnchangedAndNoLaterIdIsClosed() throws Exception {
        system("CREATE USER failer SET PASSWORD $password CHANGE NOT REQUIRED", Map.of("password", OTHER));
        try (var first = failer();
                var second = failer();
                var caller = failer()) {
            String own = newConnection("failer", first);
            String later = newConnection("failer", second);
            int denials = denials("failer");
            // The host cannot look up a null ID: its call fails, which is no refusal and is not answered as one.
            var failed = assertThrows(
                    Neo4jException.class, () -> closeRows(caller, "dbms.killConnections($ids)", own, null, later));
            assertEquals("Neo.ClientError.Procedure.ProcedureCallFailed", failed.code(), failed.getMessage());
            assertFalse(failed.getMessage().contains(NOT_FOUND), failed.getMessage());
            // The ID before the failure was closed and the one after it was not, as in the host's one call.
            awaitClosed("failer", own);
            assertTrue(connections("failer").contains(later));
            endMarker("failer-end");
            assertEquals(denials, denials("failer"), log.text());
        } finally {
            system("DROP USER failer", Map.of());
        }
    }

    @Test
    void aKernelCallerThatAsksAgainAfterAFailureHasNoLaterIdClosed() throws Exception {
        try (var first = reader();
                var second = reader()) {
            String one = newConnection("reader", first);
            String two = newConnection("reader", second);
            var api = (GraphDatabaseAPI) server.defaultDatabaseService();
            var login = api.getDependencyResolver()
                    .resolveDependency(AuthManager.class)
                    .login(AuthToken.newBasicAuthToken("neo4j", ADMIN), ClientConnectionInfo.EMBEDDED_CONNECTION);
            try (var transaction = api.beginTransaction(KernelTransaction.Type.EXPLICIT, login)) {
                var kernel = transaction.kernelTransaction();
                var procedures = kernel.procedures();
                int id = procedures
                        .procedureGet(new QualifiedName("dbms", "killConnections"), QueryLanguage.CYPHER_5)
                        .id();
                var context = new ProcedureCallContext(id, false, "neo4j", false, "", EmptyMemoryTracker.INSTANCE);
                var ids = VirtualValues.list(Values.stringValue(one), Values.NO_VALUE, Values.stringValue(two));
                try (var statement = kernel.acquireStatement();
                        var rows = procedures.procedureCallDbms(id, new AnyValue[] {ids}, context)) {
                    assertTrue(rows.hasNext());
                    assertEquals(Values.stringValue("Connection found"), rows.next()[2]);
                    var failed = assertThrows(ProcedureException.class, rows::hasNext);
                    assertNotEquals(Status.Security.Forbidden, failed.status(), failed.getMessage());
                    // The call ended with its failure: asking again processes no later ID.
                    assertFalse(rows.hasNext());
                }
                transaction.rollback();
            }
            awaitClosed("reader", one);
            assertTrue(connections("reader").contains(two));
        }
    }

    /**
     * Waits until {@code user} has {@code expected} denial lines, then requires exactly that many. The lines are
     * written from a queue, so one line being there says nothing about the next.
     */
    private void awaitDenials(String user, int expected) throws Exception {
        WaitLimit.until(expected + " denial lines of " + user, () -> denials(user) >= expected, log::textOrFailure);
        assertEquals(expected, denials(user), log.text());
    }

    /**
     * Writes a refused login of {@code name} and waits for its line. Lines are written in the order they were raised,
     * so every line raised before it is then in the log: a check after this one sees a late extra line.
     */
    private void endMarker(String name) throws Exception {
        try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(name, "not-a-password"))) {
            assertThrows(Neo4jException.class, client::verifyConnectivity);
        }
        log.await("action=AUTHENTICATION_FAILURE", "attemptedUser=" + name + " ");
    }

    /** The {@code AUTHORIZATION_DENIED} entries of {@code user} written so far. */
    private int denials(String user) throws IOException {
        return log.matching("[" + user + ":" + user + "]", "action=AUTHORIZATION_DENIED")
                .size();
    }

    /** The connection {@code driver} opens for its first query, as the administrator lists it. */
    private String newConnection(String user, Driver driver) {
        var before = connections(user);
        try (var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("RETURN 1").consume();
        }
        var added = new ArrayList<>(connections(user));
        added.removeAll(before);
        assertEquals(1, added.size(), added.toString());
        return added.get(0);
    }

    private List<String> connections(String user) {
        return listedConnections(user);
    }

    /** The connections the administrator lists without a user name. */
    private List<String> userlessConnections() {
        return listedConnections(null);
    }

    /**
     * The IDs of the connections the administrator lists for {@code user}, or without a user name when it is
     * {@code null}. Filtered here: on 5.26 the system database takes no {@code WHERE} after a call's {@code YIELD}.
     */
    private List<String> listedConnections(String user) {
        try (var session = admin.session(SessionConfig.forDatabase("system"))) {
            var ids = new ArrayList<String>();
            for (var row : session.run("CALL dbms.listConnections() YIELD connectionId, username"
                            + " RETURN connectionId, username")
                    .list()) {
                String name = row.get(1).isNull() ? null : row.get(1).asString();
                if (Objects.equals(user, name)) ids.add(row.get(0).asString());
            }
            return ids;
        }
    }

    /**
     * A Bolt 5.1 client that has said HELLO and not logged on yet, so its connection has no user name. Closing the
     * socket ends it.
     */
    private Socket connectionWithoutLogon() throws IOException {
        var socket = new Socket(server.boltURI().getHost(), server.boltURI().getPort());
        try {
            var out = socket.getOutputStream();
            var in = new DataInputStream(socket.getInputStream());
            out.write(new byte[] {0x60, 0x60, (byte) 0xB0, 0x17, 0, 0, 1, 5, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            out.flush();
            in.readFully(new byte[4]);
            var key = "user_agent".getBytes(StandardCharsets.UTF_8);
            var name = "coverage-client/1".getBytes(StandardCharsets.UTF_8);
            var hello = new ByteArrayOutputStream();
            hello.writeBytes(new byte[] {(byte) 0xB1, 0x01, (byte) 0xA1, (byte) (0x80 | key.length)});
            hello.writeBytes(key);
            hello.writeBytes(new byte[] {(byte) 0xD0, (byte) name.length});
            hello.writeBytes(name);
            out.write(new byte[] {0, (byte) hello.size()});
            out.write(hello.toByteArray());
            out.write(new byte[] {0, 0});
            out.flush();
            // The reply to HELLO, read whole: the connection is registered by then.
            for (int size = in.readUnsignedShort(); size > 0; size = in.readUnsignedShort())
                in.readFully(new byte[size]);
            return socket;
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
    }

    /** Waits until the administrator no longer lists any of the connections {@code ids} of {@code user}. */
    private void awaitClosed(String user, String... ids) throws InterruptedException {
        var open = new ArrayList<String>();
        WaitLimit.until(
                "the administrator lists none of the connections " + List.of(ids) + " of " + user,
                () -> {
                    open.clear();
                    open.addAll(connections(user));
                    open.retainAll(List.of(ids));
                    return open.isEmpty();
                },
                () -> "still open: " + open);
    }

    /** The {@code message} of each row of the procedure call, made by {@code driver} with {@code $ids}. */
    private static List<String> closeConnections(Driver driver, String call, String... ids) {
        try (var session = driver.session(SessionConfig.forDatabase("system"))) {
            return session.run("CALL " + call + " YIELD message RETURN message", Map.of("ids", List.of(ids)))
                    .list(row -> row.get(0).asString());
        }
    }

    /**
     * Each row of the procedure call, made by {@code driver} with {@code $ids}, as its connection ID, user name and
     * message.
     */
    private static List<List<String>> closeRows(Driver driver, String call, String... ids) {
        try (var session = driver.session(SessionConfig.forDatabase("system"))) {
            return session.run(
                            "CALL " + call + " YIELD connectionId, username, message"
                                    + " RETURN connectionId, username, message",
                            Map.of("ids", Arrays.asList(ids)))
                    .list(row -> List.of(
                            row.get(0).asString(),
                            row.get(1).asString(),
                            row.get(2).asString()));
        }
    }

    private Driver reader() {
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("reader", OTHER));
    }

    private Driver lister() {
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("lister", OTHER));
    }

    private Driver failer() {
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("failer", OTHER));
    }

    private void system(String statement, Map<String, Object> parameters) {
        try (Session session = admin.session(SessionConfig.forDatabase("system"))) {
            session.run(statement, parameters).consume();
        }
    }
}
