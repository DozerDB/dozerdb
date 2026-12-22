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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.dozerdb.security.AuthorizationLease;
import org.dozerdb.security.AuthorizationLifecycle;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.database.DatabaseContext;
import org.neo4j.dbms.database.DatabaseContextProvider;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.Label;
import org.neo4j.kernel.api.KernelTransactionHandle;
import org.neo4j.kernel.database.NamedDatabaseId;
import org.neo4j.kernel.impl.api.KernelTransactions;
import org.neo4j.kernel.impl.database.ResultReleaseIntegrationTest.Fixture;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/**
 * A query that begins its transaction on a database while {@code DROP DATABASE} of that database commits. The
 * query is held inside its transaction's initialisation until the drop has committed, so the database is gone by the
 * time the server looks its name up again. No transaction may stay open on the dropped database, the drop must not
 * wait for one, and the client must be told what Neo4j's Bolt and HTTP layers report for a missing database.
 */
class DropDatabaseQueryRaceIntegrationTest {
    private static final String VICTIM = "victim";
    private static final String RACER = "racer";
    private static final String RACER_PASSWORD = "racer-password-188";
    private static final String NOT_FOUND = "Neo.ClientError.Database.DatabaseNotFound";
    private static final String START_FAILED = "Neo.DatabaseError.Transaction.TransactionStartFailed";

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"bolt", "http"})
    void aQueryRacingACommittedDropGetsDatabaseNotFoundAndLeavesNoTransactionOpen(String route) throws Exception {
        var hold = new Hold();
        try (var fixture = new Fixture(hold, Map.of())) {
            fixture.system("CREATE USER " + RACER + " SET PASSWORD '" + RACER_PASSWORD + "' CHANGE NOT REQUIRED");
            fixture.system("GRANT ROLE admin TO " + RACER);
            fixture.system("CREATE DATABASE " + VICTIM);
            var victim = (GraphDatabaseAPI)
                    fixture.server.databaseManagementService().database(VICTIM);
            assertTrue(victim.isAvailable(WaitLimit.MILLIS), "the victim never came online");
            var victimId = victim.databaseId();
            hold.victim = victimId.databaseId().uuid();
            var pool = Executors.newFixedThreadPool(2);
            try {
                var query = pool.submit(() -> route.equals("bolt") ? overBolt(fixture) : overHttp(fixture));
                assertTrue(hold.held.await(WaitLimit.SECONDS, TimeUnit.SECONDS), "the query never began");
                var drop = pool.submit(() -> {
                    fixture.system("DROP DATABASE " + VICTIM);
                    return System.nanoTime();
                });
                awaitCommittedDrop(fixture);
                long released = System.nanoTime();
                hold.release.countDown();

                String error = query.get(WaitLimit.SECONDS, TimeUnit.SECONDS);
                String open = openTransactions(fixture, victimId);
                long dropMillis =
                        TimeUnit.NANOSECONDS.toMillis(drop.get(WaitLimit.SECONDS, TimeUnit.SECONDS) - released);
                System.out.println("[measure] " + route + ": client got " + error + "; victim transactions after the "
                        + "client's error: " + open + "; DROP DATABASE ended " + dropMillis + " ms after the release");

                assertTrue(open.equals("none") || open.equals("victim stopped"), "open on the victim: " + open);
                // Not a wait limit: a drop that waits for a transaction nobody will close takes at least the shorter of
                // the default shutdown grace (10 s) and the default terminated-transaction wait (one second on 5.26).
                long bound = Math.min(
                        GraphDatabaseSettings.shutdown_transaction_end_timeout
                                .defaultValue()
                                .toMillis(),
                        GraphDatabaseInternalSettings.shutdown_terminated_transaction_wait_timeout
                                .defaultValue()
                                .toMillis());
                assertTrue(dropMillis < bound, "DROP DATABASE took " + dropMillis + " ms after the query was released");
                // Bolt reports the missing database. The HTTP API reports any failure to begin a transaction as
                // TransactionStartFailed with the cause's message (Neo4j's own mapping).
                String expected = route.equals("bolt") ? NOT_FOUND : START_FAILED;
                assertTrue(
                        error.startsWith(expected + ": ") && error.contains(VICTIM),
                        "the client's error over " + route + ": " + error);
            } finally {
                hold.release.countDown();
                pool.shutdownNow();
            }
        }
    }

    /** Runs one auto-commit query on the victim over Bolt and returns the error it got as "code: message", or "done". */
    private static String overBolt(Fixture fixture) {
        try (var driver = GraphDatabase.driver(fixture.server.boltURI(), AuthTokens.basic(RACER, RACER_PASSWORD));
                var session = driver.session(SessionConfig.forDatabase(VICTIM))) {
            session.run("RETURN 1").consume();
            return "done";
        } catch (Neo4jException failure) {
            return failure.code() + ": " + failure.getMessage();
        }
    }

    /** Runs one query on the victim through the HTTP transactional endpoint and returns its first error as "code: message". */
    private static String overHttp(Fixture fixture) throws Exception {
        URI uri = fixture.server.httpURI().resolve("db/" + VICTIM + "/tx/commit");
        var mapper = new ObjectMapper();
        String body = mapper.writeValueAsString(Map.of("statements", List.of(Map.of("statement", "RETURN 1"))));
        String credentials =
                Base64.getEncoder().encodeToString((RACER + ":" + RACER_PASSWORD).getBytes(StandardCharsets.UTF_8));
        // No try-with-resources: HttpClient is AutoCloseable only from Java 21, and the 5.26 line builds for 17.
        var client = HttpClient.newHttpClient();
        var response = client.send(
                HttpRequest.newBuilder(uri)
                        .header("Authorization", "Basic " + credentials)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        var errors = mapper.readTree(response.body()).path("errors");
        if (errors.isEmpty()) return "done";
        return errors.get(0).path("code").asText() + ": "
                + errors.get(0).path("message").asText();
    }

    /** Waits until the system graph has no committed database record of the victim. */
    private static void awaitCommittedDrop(Fixture fixture) {
        var system = fixture.server.databaseManagementService().database("system");
        WaitLimit.until("the drop of the victim has committed", () -> {
            try (var tx = system.beginTx()) {
                return tx.findNode(Label.label("Database"), "name", VICTIM) == null;
            }
        });
    }

    /** The victim's kernel transactions that are still open, while its database is still registered. */
    private static String openTransactions(Fixture fixture, NamedDatabaseId victimId) {
        var system =
                (GraphDatabaseAPI) fixture.server.databaseManagementService().database("system");
        var provider = system.getDependencyResolver().resolveDependency(DatabaseContextProvider.class);
        var context = provider.getDatabaseContext(victimId);
        if (context.isEmpty()) return "victim stopped";
        var database = ((DatabaseContext) context.get()).database();
        var transactions = database.getDependencyResolver().resolveDependency(KernelTransactions.class);
        var open = new StringBuilder();
        for (KernelTransactionHandle handle : transactions.executingTransactions()) {
            if (!handle.isOpen()) continue;
            open.append(" seq=").append(handle.getTransactionSequenceNumber());
            open.append(" terminated=").append(handle.terminationMark().isPresent());
            open.append(" executing=").append(handle.executingQuery().isPresent());
        }
        return open.isEmpty() ? "none" : open.toString().trim();
    }

    /**
     * Holds the racer's first transaction on the victim inside its initialisation, while the kernel's new-transaction
     * lock is held, until the test releases it.
     */
    private static final class Hold implements AuthorizationLifecycle {
        volatile UUID victim;
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void initialized(AuthorizationLease lease) {
            var target = victim;
            if (target == null || !target.equals(lease.databaseId())) return;
            var origin = lease.origin();
            if (origin == null || !RACER.equals(origin.executingUser())) return;
            victim = null;
            held.countDown();
            try {
                // A step the test holds paused is held for twice the wait limit, so every wait made meanwhile ends
                // first.
                release.await(2 * WaitLimit.SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
