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

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * CREATE OR REPLACE, STOP, START and DROP DATABASE take effect only when their system transaction
 * commits.
 *
 * <p>Authenticated Bolt clients issue every command and observe every outcome. The barriers sit on
 * either side of the kernel's final commit permission, both after the before-commit callbacks of
 * the system transaction and before its storage commit: a policy change or a failure placed there
 * refuses a commit whose callbacks have already run.</p>
 */
class DatabaseAdministrationCommitIntegrationTest {
    private static final String PASSWORD = "administration-password-123";

    @Test
    void stopStartAndDropWorkForAnAuthenticatedAdministrator() {
        try (var fixture = new Fixture();
                var operator = fixture.operator()) {
            fixture.createVictim();

            run(operator, "system", "STOP DATABASE victim");
            assertEquals("offline", fixture.status("victim"));
            assertThrows(Neo4jException.class, () -> fixture.kept("victim"));

            run(operator, "system", "START DATABASE victim");
            assertEquals("online", fixture.status("victim"));
            assertEquals(1, fixture.kept("victim"));

            run(operator, "system", "DROP DATABASE victim");
            assertFalse(fixture.listed("victim"));
            assertThrows(Neo4jException.class, () -> fixture.kept("victim"));

            // The name is free again and the old store did not survive the drop.
            run(fixture.admin, "system", "CREATE DATABASE victim");
            assertEquals(0, fixture.kept("victim"));
        }
    }

    @Test
    void createOrReplaceGivesARunningEmptyDatabaseAtOnce() {
        try (var fixture = new Fixture();
                var operator = fixture.operator()) {
            fixture.createVictim();

            run(operator, "system", "CREATE OR REPLACE DATABASE victim");
            assertTrue(fixture.listed("victim"));
            assertEquals("online", fixture.status("victim"));
            assertEquals(0, fixture.kept("victim"), "the replacement runs on a new, empty store");

            run(operator, "victim", "CREATE (:Kept)");
            assertEquals(1, fixture.kept("victim"));
        }
    }

    @Test
    void eachCommandOfOneExplicitTransactionTakesEffect() {
        try (var fixture = new Fixture();
                var operator = fixture.operator()) {
            for (String database : new String[] {"alpha", "beta"}) {
                run(fixture.admin, "system", "CREATE DATABASE " + database);
                run(fixture.admin, database, "CREATE (:Kept)");
            }

            inOneTransaction(operator, "STOP DATABASE alpha", "STOP DATABASE beta");
            for (String database : new String[] {"alpha", "beta"}) {
                assertEquals("offline", fixture.status(database));
                assertThrows(Neo4jException.class, () -> fixture.kept(database), database + " was left running");
            }

            inOneTransaction(operator, "START DATABASE alpha", "START DATABASE beta");
            assertEquals(1, fixture.kept("alpha"));
            assertEquals(1, fixture.kept("beta"));

            inOneTransaction(operator, "CREATE DATABASE gamma", "STOP DATABASE gamma");
            assertEquals("offline", fixture.status("gamma"));
            assertThrows(Neo4jException.class, () -> fixture.kept("gamma"), "gamma runs although listed offline");
            run(operator, "system", "START DATABASE gamma");
            assertEquals(0, fixture.kept("gamma"));

            inOneTransaction(operator, "DROP DATABASE alpha", "DROP DATABASE beta");
            assertFalse(fixture.listed("alpha"));
            assertFalse(fixture.listed("beta"));
            run(fixture.admin, "system", "CREATE DATABASE alpha");
            run(fixture.admin, "system", "CREATE DATABASE beta");
            assertEquals(0, fixture.kept("alpha"), "alpha's old store survived the drop");
            assertEquals(0, fixture.kept("beta"), "beta's old store survived the drop");
        }
    }

    @Test
    void revocationBeforeFinalCommitPermissionLeavesTheDatabaseAsItWas() {
        refusedAdministrationHasNoEffect(
                Barrier.BEFORE_COMMIT_PERMISSION, fixture -> fixture.policy("REVOKE ROLE admin FROM operator"));
    }

    @Test
    void aCommitThatFailsAfterItsCallbacksLeavesTheDatabaseAsItWas() {
        refusedAdministrationHasNoEffect(Barrier.BEFORE_COMMIT_PERMISSION, fixture -> {
            throw new IllegalStateException("commit refused by the test after the callbacks");
        });
    }

    @Test
    void aCommitThatFailsAfterItsFinalPermissionLeavesTheDatabaseAsItWas() {
        refusedAdministrationHasNoEffect(Barrier.AFTER_COMMIT_PERMISSION, fixture -> {
            throw new IllegalStateException("commit failed by the test after its final permission");
        });
    }

    /** Where the refusal runs: both follow the system transaction's before-commit callbacks and precede storage. */
    private enum Barrier {
        BEFORE_COMMIT_PERMISSION,
        AFTER_COMMIT_PERMISSION
    }

    /** The outcome a client is told for each refused command: none of them entered storage commit. */
    private static final String NOTHING_CHANGED = "CANCELLED_BEFORE_EFFECT";

    /**
     * Runs CREATE OR REPLACE, STOP, START and DROP as the operator while {@code refusal} runs at
     * {@code barrier} on the committing thread, and checks each time, as the administrator, that
     * the database is still what the system graph says it is.
     */
    private static void refusedAdministrationHasNoEffect(Barrier barrier, Consumer<Fixture> refusal) {
        var armed = new AtomicBoolean();
        var current = new AtomicReference<Fixture>();
        Runnable refuseOnce = () -> {
            if (armed.compareAndSet(true, false)) refusal.accept(current.get());
        };
        var observer = new org.dozerdb.security.AuthorizationLifecycle() {
            public void initialized(org.dozerdb.security.AuthorizationLease lease) {}

            public void beforeCommitPermission(org.dozerdb.security.AuthorizationLease lease) {
                if (barrier == Barrier.BEFORE_COMMIT_PERMISSION) refuseOnce.run();
            }

            public void commitPermitted(org.dozerdb.security.AuthorizationLease lease) {
                if (barrier == Barrier.AFTER_COMMIT_PERMISSION) refuseOnce.run();
            }
        };
        try (var fixture = new Fixture(observer)) {
            current.set(fixture);
            fixture.createVictim();
            // A first administration command creates system graph names, which commit on their own and
            // change the reported outcome; here the names exist before the refused commands run.
            for (String earlier : new String[] {
                "CREATE DATABASE earlier",
                "CREATE OR REPLACE DATABASE earlier",
                "STOP DATABASE earlier",
                "START DATABASE earlier",
                "DROP DATABASE earlier"
            }) run(fixture.admin, "system", earlier);

            var replace = refused(fixture, armed, "CREATE OR REPLACE DATABASE victim");
            assertTrue(fixture.listed("victim"));
            assertEquals("online", fixture.status("victim"));
            assertEquals(1, fixture.kept("victim"), "a refused CREATE OR REPLACE kept the database and its store");
            assertTrue(replace.getMessage().contains(NOTHING_CHANGED), replace.getMessage());

            var stop = refused(fixture, armed, "STOP DATABASE victim");
            assertEquals("online", fixture.status("victim"));
            assertEquals(1, fixture.kept("victim"), "a refused STOP left the database running");
            assertTrue(stop.getMessage().contains(NOTHING_CHANGED), stop.getMessage());

            run(fixture.admin, "system", "STOP DATABASE victim");
            var start = refused(fixture, armed, "START DATABASE victim");
            assertEquals("offline", fixture.status("victim"));
            assertThrows(Neo4jException.class, () -> fixture.kept("victim"), "a refused START started nothing");
            assertTrue(start.getMessage().contains(NOTHING_CHANGED), start.getMessage());

            run(fixture.admin, "system", "START DATABASE victim");
            var drop = refused(fixture, armed, "DROP DATABASE victim");
            assertTrue(fixture.listed("victim"));
            assertEquals("online", fixture.status("victim"));
            assertEquals(1, fixture.kept("victim"), "a refused DROP kept the database and its store");
            assertTrue(drop.getMessage().contains(NOTHING_CHANGED), drop.getMessage());

            run(fixture.admin, "system", "DROP DATABASE victim");
            assertFalse(fixture.listed("victim"));
        }
    }

    private static Neo4jException refused(Fixture fixture, AtomicBoolean armed, String command) {
        fixture.policy("GRANT ROLE admin TO operator");
        try (var operator = fixture.operator();
                var session = operator.session(SessionConfig.forDatabase("system"))) {
            // The session's first transaction is the command: nothing else of the operator commits before it.
            armed.set(true);
            var failure = assertThrows(
                    Neo4jException.class, () -> session.run(command).consume(), command);
            assertFalse(armed.get(), command + " never reached its final commit permission");
            return failure;
        } finally {
            armed.set(false);
        }
    }

    /** Runs the commands as one explicit system transaction and commits it. */
    private static void inOneTransaction(Driver driver, String... commands) {
        try (var session = driver.session(SessionConfig.forDatabase("system"));
                var transaction = session.beginTransaction()) {
            for (String command : commands) transaction.run(command).consume();
            transaction.commit();
        }
    }

    private static void run(Driver driver, String database, String query) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query).consume();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final org.neo4j.harness.Neo4j server;
        final Driver admin;

        Fixture() {
            this(org.dozerdb.security.AuthorizationLifecycle.NONE);
        }

        Fixture(org.dozerdb.security.AuthorizationLifecycle lifecycle) {
            server = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
                @Override
                protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                        org.neo4j.configuration.Config config,
                        org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                    var extra = dependencies.dependencies() == null
                            ? new org.neo4j.collection.Dependencies()
                            : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                    extra.satisfyDependency(lifecycle);
                    return super.createNeo(
                            config,
                            org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                    .dependencies(extra));
                }
            }.withDisabledServer()
                    .withConfig(GraphDatabaseSettings.auth_enabled, true)
                    .build();
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", PASSWORD))
                        .consume();
            } catch (RuntimeException | Error failure) {
                server.close();
                throw failure;
            }
            admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
            try (var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run(
                                "CREATE USER operator SET PASSWORD $password CHANGE NOT REQUIRED",
                                Map.of("password", PASSWORD))
                        .consume();
                system.run("GRANT ROLE admin TO operator").consume();
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        Driver operator() {
            return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("operator", PASSWORD));
        }

        void policy(String query) {
            run(admin, "system", query);
        }

        void createVictim() {
            run(admin, "system", "CREATE DATABASE victim");
            run(admin, "victim", "CREATE (:Kept)");
        }

        /** The number of marker nodes in the database: answers only while the database runs on its own store. */
        long kept(String database) {
            try (var session = admin.session(SessionConfig.forDatabase(database))) {
                return session.run("MATCH (n:Kept) RETURN count(n) AS n")
                        .single()
                        .get("n")
                        .asLong();
            }
        }

        boolean listed(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                return session.run("SHOW DATABASES YIELD name RETURN collect(name) AS names")
                        .single()
                        .get("names")
                        .asList()
                        .contains(database);
            }
        }

        String status(String database) {
            try (var session = admin.session(SessionConfig.forDatabase("system"))) {
                return session.run(
                                "SHOW DATABASES YIELD name, requestedStatus WHERE name = $name RETURN requestedStatus",
                                Map.of("name", database))
                        .single()
                        .get("requestedStatus")
                        .asString();
            }
        }

        @Override
        public void close() {
            admin.close();
            server.close();
        }
    }
}
