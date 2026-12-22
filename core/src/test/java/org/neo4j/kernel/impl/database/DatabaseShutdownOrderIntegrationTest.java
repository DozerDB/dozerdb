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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.graphdb.event.DatabaseEventContext;
import org.neo4j.graphdb.event.DatabaseEventListenerAdapter;

/**
 * The order in which a real server stops its databases when it shuts down: the system database last, after the
 * default database and every database created beside it, as Neo4j stops the system database after the default
 * one. The databases are real ones, created over Bolt; the order is read from the shutdown events the server
 * gives a registered database event listener, which each database sends as its stop begins.
 */
class DatabaseShutdownOrderIntegrationTest {
    private static final String PASSWORD = "shutdown-order-password-123";

    @Test
    void theSystemDatabaseStopsAfterEveryOtherDatabase() {
        var stopped = new CopyOnWriteArrayList<String>();
        var server = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build();
        try {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", PASSWORD))
                        .consume();
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD))) {
                for (String name : List.of("first", "second", "halted")) {
                    run(admin, "system", "CREATE DATABASE " + name);
                    run(admin, name, "CREATE (:Kept)");
                }
                run(admin, "system", "STOP DATABASE halted");
            }
            server.databaseManagementService().registerDatabaseEventListener(new DatabaseEventListenerAdapter() {
                @Override
                public void databaseShutdown(DatabaseEventContext event) {
                    stopped.add(event.getDatabaseName());
                }
            });
        } catch (RuntimeException | Error failure) {
            server.close();
            throw failure;
        }

        server.close();

        assertEquals(
                Set.of("neo4j", "first", "second", "system"),
                Set.copyOf(stopped),
                "every running database stops once, and one stopped earlier is not stopped again: " + stopped);
        assertEquals(4, stopped.size(), "a database was stopped twice: " + stopped);
        assertEquals("system", stopped.get(stopped.size() - 1), "the system database did not stop last: " + stopped);
        assertEquals("neo4j", stopped.get(0), "the default database did not stop first: " + stopped);
        assertTrue(stopped.indexOf("first") < stopped.indexOf("system"), stopped.toString());
        assertTrue(stopped.indexOf("second") < stopped.indexOf("system"), stopped.toString());
        assertFalse(stopped.contains("halted"), stopped.toString());
    }

    private static void run(Driver driver, String database, String query) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            session.run(query).consume();
        }
    }
}
