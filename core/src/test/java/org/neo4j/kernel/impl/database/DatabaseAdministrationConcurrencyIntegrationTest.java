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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.Driver;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;

/**
 * CREATE, STOP, START and DROP DATABASE issued concurrently by authenticated Bolt clients while other sessions query
 * those databases and the default one: a bounded concurrency test of multi-database administration.
 *
 * <ul>
 *   <li>Four administrators each own a database and cycle it three times through CREATE, a write, STOP, START, a
 *       read of the write and DROP. Every command succeeds, the write survives STOP and START, and every new
 *       database starts on an empty store.
 *   <li>Two administrators contend for one database name, each cycling six times through CREATE IF NOT EXISTS,
 *       STOP, START and DROP IF EXISTS in a different order. A command succeeds, or STOP and START report that the
 *       database does not exist.
 *   <li>Four sessions query every one of these databases and the default database round robin until the
 *       administrators finish. The default database always answers; the others answer, report that they do not
 *       exist or are unavailable, or meet the drop race described below.
 *   <li>No deadlock: every thread ends within the shared wait limit. Afterwards every database the server lists has
 *       its requested status as its current status, none of the owned databases is left, and the contended
 *       database answers exactly when it is listed online.
 * </ul>
 *
 * <p>A transient error ({@code Neo.TransientError.*}, for example a deadlock the lock manager detected between two
 * system transactions) is the documented retry signal: an administrator retries such a command, up to ten times, and
 * the count is printed.
 *
 * <p>A reader's query of a database that an administrator drops during the run may fail with
 * {@code Neo.DatabaseError.Transaction.TransactionCommitFailed}: Neo4j's router can read a system-graph record of the
 * database that the concurrent drop has just deleted, and the query fails to load it. This is a known race in Neo4j
 * and is accepted, never for the default database; each occurrence is counted and printed. Any other outcome fails
 * the test.
 *
 * <p>The closing checks include the system graph itself: SHOW DATABASES answers, and no {@code Database} or
 * {@code DatabaseName} record is left without its name. In earlier versions a CREATE DATABASE that lost a race for
 * its name could commit such records; the smaller tests below pin the single races behind that, one command against
 * one open transaction.
 */
class DatabaseAdministrationConcurrencyIntegrationTest {
    private static final int OWNERS = 4;
    private static final int OWNED_ROUNDS = 3;
    private static final int CONTENDERS = 2;
    private static final int CONTENDED_ROUNDS = 6;
    private static final int READERS = 4;
    private static final int RETRIES = 10;
    private static final String NOT_FOUND = "Neo.ClientError.Database.DatabaseNotFound";
    private static final String EXISTS = "Neo.ClientError.Database.ExistingDatabaseFound";
    private static final String COMMIT_FAILED = "Neo.DatabaseError.Transaction.TransactionCommitFailed";
    private static final String DROP_RACE = "accepted drop race";

    private final ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
    private final Map<String, AtomicLong> outcomes = new ConcurrentHashMap<>();
    private final AtomicBoolean stop = new AtomicBoolean();
    /** The last message the server gave with each failure code, for the report of a violation. */
    private final Map<String, String> messages = new ConcurrentHashMap<>();

    @Test
    void concurrentDatabaseAdministrationKeepsEveryCommandAndQueryWithinItsOutcomes() throws Exception {
        try (var fixture = new Fixture()) {
            concurrentPhase(fixture);
            assertTrue(
                    outcomes.getOrDefault("neo4j count", new AtomicLong()).get() > 0,
                    "the default database was never queried: " + outcomes);
            System.out.println("[measure] database administration concurrency: outcomes " + outcomes);
        }
    }

    @Test
    void concurrentDatabaseAdministrationKeepsEveryDatabaseConsistent() throws Exception {
        try (var fixture = new Fixture()) {
            concurrentPhase(fixture);
            closingChecks(fixture);
        }
    }

    /**
     * The administrators and readers, run to the end: no thread outlives the wait limit and no outcome is outside
     * its allowed set.
     */
    private void concurrentPhase(Fixture fixture) throws Exception {
        var databases = new ArrayList<String>();
        databases.add("neo4j");
        databases.add("contended");
        for (int owner = 0; owner < OWNERS; owner++) databases.add("owned" + owner);

        var pool = Executors.newFixedThreadPool(OWNERS + CONTENDERS + READERS);
        var administrators = new ArrayList<Future<?>>();
        var readers = new ArrayList<Future<?>>();
        try {
            for (int reader = 0; reader < READERS; reader++) {
                int offset = reader;
                readers.add(pool.submit(() -> {
                    read(fixture.admin, databases, offset);
                    return null;
                }));
            }
            for (int owner = 0; owner < OWNERS; owner++) {
                String name = "owned" + owner;
                administrators.add(pool.submit(() -> {
                    own(fixture.admin, name);
                    return null;
                }));
            }
            for (int contender = 0; contender < CONTENDERS; contender++) {
                int offset = contender * 2;
                administrators.add(pool.submit(() -> {
                    contend(fixture.admin, offset);
                    return null;
                }));
            }
            for (var administrator : administrators) administrator.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
        } finally {
            stop.set(true);
            pool.shutdown();
        }
        for (var reader : readers) reader.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
        assertTrue(pool.awaitTermination(WaitLimit.SECONDS, TimeUnit.SECONDS), "threads still running");
        if (!violations.isEmpty()) printServerFailures(fixture);
        assertTrue(
                violations.isEmpty(),
                () -> violations.size() + " violations: " + List.copyOf(violations) + "; messages " + messages);
        System.out.println("[measure] database administration concurrency: " + DROP_RACE + " "
                + outcomes.getOrDefault(DROP_RACE, new AtomicLong()));
    }

    /** Afterwards: the listed statuses agree, the owned databases are gone and the contended one answers when online. */
    private void closingChecks(Fixture fixture) {
        var listed = new HashMap<String, List<String>>();
        try (var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            session.run("SHOW DATABASES YIELD name, requestedStatus, currentStatus")
                    .forEachRemaining(row -> listed.put(
                            row.get("name").asString(),
                            List.of(
                                    row.get("requestedStatus").asString(),
                                    row.get("currentStatus").asString())));
        }
        for (var entry : listed.entrySet())
            assertEquals(
                    entry.getValue().get(0),
                    entry.getValue().get(1),
                    entry.getKey() + ": requested and current status differ");
        for (int owner = 0; owner < OWNERS; owner++)
            assertTrue(!listed.containsKey("owned" + owner), "owned" + owner + " is still listed: " + listed);
        assertEquals(List.of("online", "online"), listed.get("neo4j"));
        assertEquals(List.of("online", "online"), listed.get("system"));
        var contended = listed.get("contended");
        String answer = query(fixture.admin, "contended");
        if (contended != null && contended.get(0).equals("online"))
            assertTrue(answer.startsWith("count "), "contended is online but answers " + answer);
        else assertTrue(!answer.startsWith("count "), "contended is " + contended + " but answers " + answer);
        assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
    }

    /**
     * A second CREATE DATABASE of a name is refused as a client error, and the refused command writes nothing. The
     * test JVM runs Cypher's assertions, with which the refusal was once lost and the command's records committed.
     */
    @Test
    void aDuplicateCreateIsRefusedAndLeavesNoRecord() {
        assertTrue(org.neo4j.cypher.internal.util.AssertionRunner.ASSERTIONS_ENABLED, "Cypher assertions are off");
        try (var fixture = new Fixture()) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE twice"));
            assertEquals(EXISTS, attempt(fixture.admin, "CREATE DATABASE twice"), () -> "messages " + messages);
            assertEquals(
                    "Failed to create the specified database 'twice': Database name or alias already exists.",
                    messages.get(EXISTS));
            try (var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                session.run("CREATE DATABASE twice").consume();
                throw new AssertionError("a third CREATE DATABASE twice succeeded");
            } catch (Neo4jException refused) {
                // Neo4j's GQL status for a database that already exists: the failure's own status in 5.26, the
                // cause of the general 42001 from 2026.10.
                var statuses = new ArrayList<String>();
                for (Neo4jException status = refused;
                        status != null;
                        status = status.gqlCause().orElse(null)) statuses.add(status.gqlStatus());
                assertTrue(statuses.contains("42N11"), "GQL statuses " + statuses);
            }
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
            assertEquals(1, listed(fixture, "twice"), "databases listed as twice");
            assertEquals("count 0", query(fixture.admin, "twice"));
        }
    }

    /** STOP, START, ALTER and DROP DATABASE of a name no database has are client errors, not failures of the server. */
    @Test
    void aCommandOnAMissingDatabaseIsAClientError() {
        try (var fixture = new Fixture()) {
            var commands = Map.of(
                    "STOP DATABASE missing", "stop",
                    "START DATABASE missing", "start",
                    "ALTER DATABASE missing SET ACCESS READ ONLY", "alter",
                    "DROP DATABASE missing", "delete");
            for (var command : commands.entrySet()) {
                messages.clear();
                assertEquals(NOT_FOUND, attempt(fixture.admin, command.getKey()), () -> command + ": " + messages);
                assertEquals(
                        "Failed to " + command.getValue()
                                + " the specified database 'missing': Database does not exist.",
                        messages.get(NOT_FOUND),
                        command.getKey());
            }
            assertEquals("done", attempt(fixture.admin, "DROP DATABASE missing IF EXISTS"));
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
        }
    }

    /**
     * CREATE DATABASE IF NOT EXISTS issued while another transaction that creates the name is still open: it waits,
     * then does nothing, as the database exists by then. It neither fails nor leaves a record of its own.
     */
    @Test
    void aCreateIfNotExistsThatLosesTheRaceDoesNothing() throws Exception {
        try (var fixture = new Fixture()) {
            String outcome = raced(fixture, "CREATE DATABASE raced", "CREATE DATABASE raced IF NOT EXISTS");
            assertEquals("done", outcome, () -> "messages " + messages);
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
            assertEquals(1, listed(fixture, "raced"), "databases listed as raced");
            assertEquals("count 0", query(fixture.admin, "raced"));
        }
    }

    /**
     * DROP DATABASE IF EXISTS issued while another transaction that drops the name is still open: it waits, then
     * does nothing, as the database is gone by then. Only the drop that removed the database orders the deletion
     * of its files; a second order would later be carried out against a database created under the name since.
     */
    @Test
    void aDropIfExistsThatLosesTheRaceOrdersNoDeletion() throws Exception {
        try (var fixture = new Fixture()) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            String outcome = raced(fixture, "DROP DATABASE raced", "DROP DATABASE raced IF EXISTS");
            assertEquals("done", outcome, () -> "messages " + messages);
            assertEquals(0, listed(fixture, "raced"), "databases listed as raced");
            assertEquals(1, deletionRecords(fixture, "raced"), "records of a drop of raced");
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            assertEquals("count 0", query(fixture.admin, "raced"));
        }
    }

    /**
     * STOP, START and ALTER DATABASE issued while another transaction that drops the database is still open: each
     * waits, then answers that the database does not exist, a client error. Without the wait, the command found the
     * database, lost it before its write and answered a failure of the server.
     */
    @Test
    void aStopStartOrAlterThatLosesToADropAnswersNotFound() throws Exception {
        try (var fixture = new Fixture()) {
            for (String command : List.of(
                    "STOP DATABASE raced", "START DATABASE raced", "ALTER DATABASE raced SET ACCESS READ ONLY")) {
                assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
                messages.clear();
                String outcome = raced(fixture, "DROP DATABASE raced", command);
                assertEquals(NOT_FOUND, outcome, () -> command + ": messages " + messages);
                String action = command.split(" ")[0].toLowerCase(java.util.Locale.ROOT);
                assertEquals(
                        "Failed to " + action + " the specified database 'raced': Database does not exist.",
                        messages.get(NOT_FOUND),
                        command);
                assertEquals(0, listed(fixture, "raced"), "databases listed as raced");
            }
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
        }
    }

    /**
     * CREATE OR REPLACE DATABASE issued while another transaction that drops the name is still open: it waits, then
     * creates the database, with nothing to replace. It orders no deletion of its own, which would later be carried
     * out against the database it has just created.
     */
    @Test
    void aCreateOrReplaceThatLosesToADropOrdersNoDeletion() throws Exception {
        try (var fixture = new Fixture()) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            String outcome = raced(fixture, "DROP DATABASE raced", "CREATE OR REPLACE DATABASE raced");
            assertEquals("done", outcome, () -> "messages " + messages);
            assertEquals(1, deletionRecords(fixture, "raced"), "records of a drop of raced");
            assertEquals(1, listed(fixture, "raced"), "databases listed as raced");
            assertEquals("count 0", query(fixture.admin, "raced"));
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
        }
    }

    /**
     * DROP DATABASE issued while another transaction that replaces the database is still open: it waits, then drops
     * the new database. Without the wait, it removed nothing and still ordered a deletion, which stayed beside the
     * new database of the same name.
     */
    @Test
    void aDropThatLosesToACreateOrReplaceDropsTheNewDatabase() throws Exception {
        try (var fixture = new Fixture()) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            String outcome = raced(fixture, "CREATE OR REPLACE DATABASE raced", "DROP DATABASE raced");
            assertEquals("done", outcome, () -> "messages " + messages);
            assertEquals(0, listed(fixture, "raced"), "databases listed as raced");
            assertEquals(2, deletionRecords(fixture, "raced"), "records of a drop of raced: the replaced, the new");
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            assertEquals("count 0", query(fixture.admin, "raced"));
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
        }
    }

    /**
     * A DROP DATABASE IF EXISTS that lost to another drop and whose transaction is still open when the name is
     * created again: it did nothing, and its commit does nothing to the new database. In 1.2.1 such a transaction
     * had ordered a drop by name, and its commit removed the files of the database created since.
     */
    @Test
    void aLostDropCommittedAfterTheNameIsCreatedAgainLeavesTheNewDatabase() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture();
                var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE raced"));
            var lost = session.beginTransaction();
            try (var winner = fixture.admin.session(SessionConfig.forDatabase("system"));
                    var open = winner.beginTransaction()) {
                open.run("DROP DATABASE raced").consume();
                Future<?> waiting = pool.submit(
                        () -> lost.run("DROP DATABASE raced IF EXISTS").consume());
                assertWaits(waiting, "DROP DATABASE raced IF EXISTS");
                open.commit();
                waiting.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
            }
            // The lost drop's transaction is open: it holds database administration, so the name cannot be taken
            // between its decision and its commit.
            Future<String> created = pool.submit(() -> attempt(fixture.admin, "CREATE DATABASE raced"));
            assertWaits(created, "CREATE DATABASE raced");
            lost.commit();
            assertEquals("done", created.get(WaitLimit.SECONDS, TimeUnit.SECONDS), () -> "messages " + messages);
            try (var data = fixture.admin.session(SessionConfig.forDatabase("raced"))) {
                data.run("CREATE (:Kept)").consume();
            }
            assertEquals(1, deletionRecords(fixture, "raced"), "records of a drop of raced");
            assertEquals(1, listed(fixture, "raced"), "databases listed as raced");
            assertEquals("count 1", query(fixture.admin, "raced"));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A database command issued while a transaction that holds a security command is open, and the reverse: the two
     * kinds of command lock different records, so neither waits for the other without end. Each finishes, or is
     * refused as a transient failure the client retries.
     */
    @Test
    void aDatabaseCommandAndASecurityCommandDoNotBlockEachOtherForGood() throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (var fixture = new Fixture()) {
            try (var session = fixture.admin.session(SessionConfig.forDatabase("system"));
                    var open = session.beginTransaction()) {
                open.run("CREATE USER beside SET PASSWORD 'beside-the-database' CHANGE NOT REQUIRED")
                        .consume();
                Future<String> database = pool.submit(() -> attempt(fixture.admin, "CREATE DATABASE beside"));
                assertEquals("done", database.get(WaitLimit.SECONDS, TimeUnit.SECONDS), () -> "" + messages);
                open.commit();
            }
            try (var session = fixture.admin.session(SessionConfig.forDatabase("system"));
                    var open = session.beginTransaction()) {
                open.run("STOP DATABASE beside").consume();
                Future<String> security = pool.submit(() -> attempt(fixture.admin, "DROP USER beside"));
                assertEquals("done", security.get(WaitLimit.SECONDS, TimeUnit.SECONDS), () -> "" + messages);
                open.commit();
            }
            assertEquals(1, listed(fixture, "beside"), "databases listed as beside");
            assertEquals(List.of(), namelessRecords(fixture), "database records without a name");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The wait for a running database command is bounded by the lock acquisition timeout, where one is set: the
     * waiting command is refused, as a failure the client may retry, and the command it waited for is unaffected.
     */
    @Test
    void aWaitingDatabaseCommandGivesUpAtTheLockAcquisitionTimeout() {
        // Not a wait limit: the product setting under test.
        var timeout = java.time.Duration.ofSeconds(1);
        try (var fixture = new Fixture(
                        org.dozerdb.security.AuthorizationLifecycle.NONE,
                        Map.of(org.neo4j.configuration.GraphDatabaseSettings.lock_acquisition_timeout, timeout));
                var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE held"));
            try (var open = session.beginTransaction()) {
                open.run("STOP DATABASE held").consume();
                try (var other = fixture.admin.session(SessionConfig.forDatabase("system"))) {
                    other.run("CREATE DATABASE waiting").consume();
                    throw new AssertionError("CREATE DATABASE did not wait for the open transaction");
                } catch (Neo4jException refused) {
                    assertEquals(
                            "Neo.TransientError.Transaction.LockAcquisitionTimeout",
                            refused.code(),
                            String.valueOf(refused.getMessage()));
                }
                open.commit();
            }
            assertEquals(0, listed(fixture, "waiting"), "databases listed as waiting");
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE waiting"));
        }
    }

    /**
     * A system graph without the record of the system database gives the commands nothing to lock: they are
     * refused, not run unserialised.
     */
    @Test
    void aDatabaseCommandIsRefusedWhenTheSystemDatabaseRecordIsMissing() {
        try (var fixture = new Fixture()) {
            var system = fixture.server.databaseManagementService().database("system");
            rename(system, "system", "mislaid");
            try {
                String outcome = attempt(fixture.admin, "CREATE DATABASE unlocked");
                assertTrue(!outcome.equals("done"), "CREATE DATABASE ran without the lock");
                assertTrue(
                        String.valueOf(messages.get(outcome)).contains("cannot be run one at a time"),
                        () -> "messages " + messages);
            } finally {
                rename(system, "mislaid", "system");
            }
            assertEquals(0, listed(fixture, "unlocked"), "databases listed as unlocked");
            assertEquals("done", attempt(fixture.admin, "CREATE DATABASE unlocked"));
        }
    }

    private static void rename(org.neo4j.graphdb.GraphDatabaseService system, String from, String to) {
        try (var tx = system.beginTx()) {
            tx.findNode(org.neo4j.graphdb.Label.label("Database"), "name", from).setProperty("name", to);
            tx.commit();
        }
    }

    /** Requires that the command is still running after the window in which it would have finished unhindered. */
    private static void assertWaits(Future<?> command, String what) throws Exception {
        try {
            // Not a wait limit: the window in which the command must not finish, as it has to wait for an open
            // transaction; long enough for it to reach that wait.
            Object early = command.get(2, TimeUnit.SECONDS);
            throw new AssertionError(what + " did not wait for the open transaction: " + early);
        } catch (java.util.concurrent.TimeoutException waiting) {
            // expected
        }
    }

    /**
     * Runs {@code first} in an explicit system transaction and, while that is open, {@code second} in a session of
     * its own; commits the first once the second has had time to reach whatever it waits for.
     *
     * @return the second command's outcome, as {@link #attempt} gives it
     */
    private String raced(Fixture fixture, String first, String second) throws Exception {
        var pool = Executors.newSingleThreadExecutor();
        try (var session = fixture.admin.session(SessionConfig.forDatabase("system"));
                var open = session.beginTransaction()) {
            open.run(first).consume();
            Future<String> loser = pool.submit(() -> attempt(fixture.admin, second));
            assertWaits(loser, second);
            open.commit();
            return loser.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** How many drops of a database of the name the system database records, each with its deletion of files. */
    private static long deletionRecords(Fixture fixture, String name) {
        var system = fixture.server.databaseManagementService().database("system");
        try (var tx = system.beginTx()) {
            return tx.findNodes(org.neo4j.graphdb.Label.label("DeletedDatabase"), "name", name).stream()
                    .count();
        }
    }

    /** How many databases SHOW DATABASES lists under the name; the command itself must succeed. */
    private static long listed(Fixture fixture, String name) {
        try (var session = fixture.admin.session(SessionConfig.forDatabase("system"))) {
            return session
                    .run("SHOW DATABASES YIELD name")
                    .list(row -> row.get("name").asString())
                    .stream()
                    .filter(name::equals)
                    .count();
        }
    }

    /** The {@code Database} and {@code DatabaseName} records of the system graph that have no name. */
    private static List<String> namelessRecords(Fixture fixture) {
        var nameless = new ArrayList<String>();
        var system = fixture.server.databaseManagementService().database("system");
        try (var tx = system.beginTx()) {
            for (String label : List.of("Database", "DatabaseName")) {
                try (var nodes = tx.findNodes(org.neo4j.graphdb.Label.label(label))) {
                    nodes.stream()
                            .filter(node -> !node.hasProperty("name"))
                            .forEach(node -> nameless.add(label + " " + node.getElementId()));
                }
            }
        }
        return nameless;
    }

    /** One owner's cycles: every command must succeed, and the database keeps its own store until it is dropped. */
    private void own(Driver admin, String name) {
        for (int round = 0; round < OWNED_ROUNDS && violations.isEmpty(); round++) {
            administer(admin, "CREATE DATABASE " + name);
            expectCount(admin, name, 0, "a new database starts empty");
            run(admin, name, "CREATE (:Kept)");
            administer(admin, "STOP DATABASE " + name);
            administer(admin, "START DATABASE " + name);
            expectCount(admin, name, 1, "the write survives STOP and START");
            administer(admin, "DROP DATABASE " + name);
        }
    }

    /** One contender's cycles over the shared name, starting at a different command than the other. */
    private void contend(Driver admin, int offset) {
        var commands = List.of(
                "CREATE DATABASE contended IF NOT EXISTS",
                "STOP DATABASE contended",
                "START DATABASE contended",
                "DROP DATABASE contended IF EXISTS");
        for (int step = 0; step < CONTENDED_ROUNDS * commands.size() && violations.isEmpty(); step++) {
            String command = commands.get((step + offset) % commands.size());
            String outcome = attempt(admin, command);
            boolean allowed = outcome.equals("done")
                    || (outcome.equals(NOT_FOUND) && (command.startsWith("STOP") || command.startsWith("START")));
            count(command.split(" ")[0] + " " + outcome);
            if (!allowed) violations.add(command + " got " + outcome);
        }
    }

    /** A session querying the databases round robin until the administrators finish. */
    private void read(Driver admin, List<String> databases, int offset) {
        for (int step = offset; !stop.get(); step++) {
            String database = databases.get(step % databases.size());
            String outcome = query(admin, database);
            boolean answered = outcome.startsWith("count ");
            count(database.replaceAll("[0-9]+$", "") + (answered ? " count" : " " + outcome));
            if (answered) continue;
            boolean dropRace = !database.equals("neo4j") && outcome.equals(COMMIT_FAILED);
            if (dropRace) count(DROP_RACE);
            if (database.equals("neo4j")
                    || !(outcome.equals(NOT_FOUND) || outcome.startsWith("Neo.TransientError.") || dropRace))
                violations.add("query of " + database + " got " + outcome);
        }
    }

    /** An administration command that must succeed; transient errors are retried. */
    private void administer(Driver admin, String command) {
        String outcome = attempt(admin, command);
        count(command.split(" ")[0] + " " + outcome);
        if (!outcome.equals("done")) violations.add(command + " got " + outcome);
    }

    /** Runs a command on the system database: {@code done}, or the code of the last failure after retries. */
    private String attempt(Driver admin, String command) {
        String outcome = "done";
        for (int attempt = 0; attempt < RETRIES; attempt++) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                session.run(command).consume();
                return "done";
            } catch (Neo4jException failure) {
                outcome = failure.code();
                messages.put(outcome, String.valueOf(failure.getMessage()));
                if (!outcome.startsWith("Neo.TransientError.")) return outcome;
                count("retried " + outcome);
            }
        }
        return outcome;
    }

    private void expectCount(Driver admin, String database, long expected, String why) {
        String outcome = query(admin, database);
        if (!outcome.equals("count " + expected))
            violations.add(database + ": expected count " + expected + " (" + why + ") but got " + outcome);
    }

    private void run(Driver admin, String database, String statement) {
        try (var session = admin.session(SessionConfig.forDatabase(database))) {
            session.run(statement).consume();
        } catch (Neo4jException failure) {
            violations.add(statement + " on " + database + " got " + failure.code() + ": " + failure.getMessage());
        }
    }

    /** {@code count <n>} of the marker nodes in the database, or the code of the failure. */
    private String query(Driver admin, String database) {
        try (var session = admin.session(SessionConfig.forDatabase(database))) {
            return "count "
                    + session.run("MATCH (n:Kept) RETURN count(n) AS n")
                            .single()
                            .get("n")
                            .asLong();
        } catch (Neo4jException failure) {
            messages.put(failure.code(), String.valueOf(failure.getMessage()));
            return failure.code();
        }
    }

    /** The server's own record of the failures, with their stack traces, from its debug log. */
    private static void printServerFailures(Fixture fixture) throws java.io.IOException {
        var debug = fixture.server
                .config()
                .get(org.neo4j.configuration.GraphDatabaseSettings.logs_directory)
                .resolve("debug.log");
        if (!java.nio.file.Files.exists(debug)) return;
        var lines = java.nio.file.Files.readAllLines(debug);
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).contains(" ERROR ") && !lines.get(i).contains(" WARN ")) continue;
            System.out.println("[server] " + lines.get(i));
            for (int j = i + 1; j < lines.size() && j < i + 60 && !lines.get(j).matches("^\\d{4}-.*"); j++)
                System.out.println("[server]   " + lines.get(j));
        }
    }

    private void count(String outcome) {
        outcomes.computeIfAbsent(outcome, key -> new AtomicLong()).incrementAndGet();
    }
}
