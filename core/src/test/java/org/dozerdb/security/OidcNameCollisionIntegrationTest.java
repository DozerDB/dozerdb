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

import static org.dozerdb.security.OidcIdentityMappingIntegrationTest.bearer;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.dozerdb.security.OidcAdmissionIntegrationTest.Provider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Transaction;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.Neo4j;

/**
 * An external identity that is not linked to a local user never counts as a local user or as another provider's
 * identity in the checks that let users act on their own work, whatever its username claim. Observed through real
 * Bolt clients against the real kernel and a controlled HTTPS provider.
 */
class OidcNameCollisionIntegrationTest {
    private static final String FORBIDDEN = "Neo.ClientError.Security.Forbidden";
    private static final String ADMIN_PASSWORD = "oidc-admin-canary-123";
    private static final String BOB_PASSWORD = "bob-password-123";

    @Test
    void unlinkedIdentitiesNeverActOnTheWorkOfASameNamedLocalUserOrAnotherProvidersIdentity(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = OidcIdentityMappingIntegrationTest.secondProvider(
                                OidcAdmissionIntegrationTest.configured(provider), provider, "/db-service=reader")
                        .withConfig(
                                DozerDbSettings.authentication_providers,
                                List.of("native", "oidc-fixture", "oidc-second"))
                        .withConfig(
                                DozerDbSettings.authorization_providers,
                                List.of("native", "oidc-fixture", "oidc-second"))
                        .build();
                var admin = OidcIdentityMappingIntegrationTest.admin(server);
                var work = new Work()) {
            OidcIdentityMappingIntegrationTest.seed(admin);
            try (var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE USER bob SET PASSWORD '" + BOB_PASSWORD + "' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE reader TO bob").consume();
                system.run("CREATE DATABASE bobhome").consume();
                system.run("ALTER USER bob SET HOME DATABASE bobhome").consume();
            }
            var nativeBob = work.driver(server, AuthTokens.basic("bob", BOB_PASSWORD));
            // Forward: an external identity whose username claim is a local administrator's or a local
            // non-administrator's name.
            for (var victim : List.of(
                    Map.entry("neo4j", AuthTokens.basic("neo4j", ADMIN_PASSWORD)),
                    Map.entry("bob", AuthTokens.basic("bob", BOB_PASSWORD)))) {
                String name = victim.getKey();
                var local = work.driver(server, victim.getValue());
                var held = work.transaction(local, "local-" + name);
                String id = transactionId(admin, "local-" + name);
                var external =
                        work.driver(server, bearer(provider.token(name, List.of("/db-service")), "oidc-fixture"));
                assertEquals(0, visible(external, name), name);
                assertEquals("Transaction not found.", terminate(external, id), name);
                assertEquals(1, held.run("RETURN 1 AS one").single().get("one").asInt(), name);
                var connection = freshConnection(server, admin, name, victim.getValue(), work);
                assertEquals(List.of(), connections(external, name), name);
                assertEquals("No connection found with this id", kill(external, connection), name);
                assertTrue(connections(admin, name).contains(connection), name);
                assertEquals(FORBIDDEN, refusal(external, "SHOW USER " + name + " PRIVILEGES"), name);
                // Its own privileges are those of the roles it acts with, under its own name: never the local
                // user's.
                assertEquals(
                        Set.of("oidc-fixture:" + name + " PUBLIC", "oidc-fixture:" + name + " reader"),
                        ownPrivilegeRoles(external),
                        name);
                // Its own details are its own, not the local user's.
                var current = rows(
                                external,
                                "system",
                                "SHOW CURRENT USER YIELD user, home, passwordChangeRequired",
                                Map.of())
                        .get(0);
                assertEquals("oidc-fixture:" + name, current.get("user"));
                assertNull(current.get("home"), name);
                assertNull(current.get("passwordChangeRequired"), name);
                // The local user's home database is not the external identity's default.
                assertEquals("neo4j", defaultDatabase(external), name);
            }
            assertEquals("bobhome", defaultDatabase(nativeBob));

            // Each identity still manages its own work under its qualified name, and the local user cannot act
            // on it by name.
            var externalBob =
                    work.driver(server, bearer(provider.token("bob", List.of("/db-service")), "oidc-fixture"));
            var own = work.transaction(externalBob, "external-bob");
            String ownId = transactionId(admin, "external-bob");
            assertEquals(1, visible(externalBob, "oidc-fixture:bob"));
            assertFalse(connections(externalBob, "oidc-fixture:bob").isEmpty());
            assertEquals(0, visible(nativeBob, "oidc-fixture:bob"));
            assertEquals(List.of(), connections(nativeBob, "oidc-fixture:bob"));
            assertEquals("Transaction not found.", terminate(nativeBob, ownId));
            assertEquals(1, own.run("RETURN 1 AS one").single().get("one").asInt());
            var ownConnection = freshConnection(
                    server,
                    admin,
                    "oidc-fixture:bob",
                    bearer(provider.token("bob", List.of("/db-service")), "oidc-fixture"),
                    work);
            assertEquals("No connection found with this id", kill(nativeBob, ownConnection));
            assertTrue(connections(admin, "oidc-fixture:bob").contains(ownConnection));
            // An administrator still sees it, under the qualified name.
            assertEquals(1, visible(admin, "oidc-fixture:bob"));
            assertEquals("Transaction terminated.", terminate(externalBob, ownId));
            assertThrows(Neo4jException.class, () -> own.run("RETURN 1").consume());

            // Two providers, one username: separate identities.
            var first = work.driver(server, bearer(provider.token("carol", List.of("/db-service")), "oidc-fixture"));
            var second = work.driver(server, bearer(provider.token("carol", List.of("/db-service")), "oidc-second"));
            var carol = work.transaction(first, "first-carol");
            String carolId = transactionId(admin, "first-carol");
            assertEquals("oidc-second:carol", currentUser(second));
            assertEquals(0, visible(second, "oidc-fixture:carol"));
            assertEquals(List.of(), connections(second, "oidc-fixture:carol"));
            assertEquals("Transaction not found.", terminate(second, carolId));
            assertEquals(1, carol.run("RETURN 1 AS one").single().get("one").asInt());
            var carolConnection = freshConnection(
                    server,
                    admin,
                    "oidc-fixture:carol",
                    bearer(provider.token("carol", List.of("/db-service")), "oidc-fixture"),
                    work);
            assertEquals("No connection found with this id", kill(second, carolConnection));
            assertTrue(connections(admin, "oidc-fixture:carol").contains(carolConnection));
            // Each sees only its own privileges, under its own name.
            assertEquals(Set.of("oidc-second:carol PUBLIC", "oidc-second:carol reader"), ownPrivilegeRoles(second));
        }
    }

    /** Drivers, sessions and open transactions closed together. */
    static final class Work implements AutoCloseable {
        private final List<AutoCloseable> resources = new ArrayList<>();

        Driver driver(Neo4j server, AuthToken auth) {
            var driver = GraphDatabase.driver(server.boltURI(), auth);
            driver.verifyConnectivity();
            resources.add(driver);
            return driver;
        }

        Transaction transaction(Driver driver, String canary) {
            Session session = driver.session(SessionConfig.forDatabase("neo4j"));
            resources.add(session);
            var tx = session.beginTransaction(TransactionConfig.builder()
                    .withMetadata(Map.of("canary", canary))
                    .build());
            tx.run("MATCH (n:OidcProbe) RETURN n.value").consume();
            return tx;
        }

        @Override
        public void close() {
            for (int i = resources.size() - 1; i >= 0; i--)
                try {
                    resources.get(i).close();
                } catch (Exception ignored) {
                    // A terminated transaction or closed connection is expected here.
                }
        }
    }

    static List<Map<String, Object>> rows(Driver driver, String database, String query, Map<String, Object> params) {
        try (var session = driver.session(SessionConfig.forDatabase(database))) {
            return session.run(query, params).list(r -> r.asMap());
        }
    }

    static String transactionId(Driver admin, String canary) {
        return (String) rows(
                        admin,
                        "neo4j",
                        "SHOW TRANSACTIONS YIELD transactionId, metaData WHERE metaData.canary = $canary "
                                + "RETURN transactionId",
                        Map.of("canary", canary))
                .get(0)
                .get("transactionId");
    }

    /** Transactions of {@code user} the client sees, other than the inspecting query's own. */
    static long visible(Driver driver, String user) {
        return (long) rows(
                        driver,
                        "neo4j",
                        "SHOW TRANSACTIONS YIELD username, currentQuery WHERE username = $user "
                                + "AND NOT currentQuery STARTS WITH 'SHOW TRANSACTIONS' RETURN count(*) AS rows",
                        Map.of("user", user))
                .get(0)
                .get("rows");
    }

    /** The user and role of each privilege row {@code SHOW USER PRIVILEGES} reports to the client itself. */
    static Set<String> ownPrivilegeRoles(Driver driver) {
        return rows(driver, "system", "SHOW USER PRIVILEGES YIELD user, role", Map.of()).stream()
                .map(row -> row.get("user") + " " + row.get("role"))
                .collect(Collectors.toSet());
    }

    static String terminate(Driver driver, String id) {
        return (String)
                rows(driver, "neo4j", "TERMINATE TRANSACTIONS $id YIELD message RETURN message", Map.of("id", id))
                        .get(0)
                        .get("message");
    }

    static List<String> connections(Driver driver, String user) {
        // The 5.26 system database takes no WHERE after a procedure call's YIELD: the rows are filtered here.
        return rows(
                        driver,
                        "system",
                        "CALL dbms.listConnections() YIELD connectionId, username RETURN connectionId, username",
                        Map.of())
                .stream()
                .filter(row -> user.equals(row.get("username")))
                .map(row -> (String) row.get("connectionId"))
                .toList();
    }

    /** The message of closing connection {@code id}: another user's connection is answered as not found. */
    static String kill(Driver driver, String id) {
        return (String)
                rows(driver, "system", "CALL dbms.killConnection($id) YIELD message RETURN message", Map.of("id", id))
                        .get(0)
                        .get("message");
    }

    /** A connection of the local user opened by none of the clients under test. */
    static String freshConnection(Neo4j server, Driver admin, String name, AuthToken auth, Work work) {
        var before = connections(admin, name);
        work.driver(server, auth);
        var added = new ArrayList<>(connections(admin, name));
        added.removeAll(before);
        assertEquals(1, added.size(), added.toString());
        return added.get(0);
    }

    static String refusal(Driver driver, String command) {
        return assertThrows(Neo4jException.class, () -> rows(driver, "system", command, Map.of()), command)
                .code();
    }

    static String currentUser(Driver driver) {
        return (String) rows(driver, "system", "SHOW CURRENT USER YIELD user", Map.of())
                .get(0)
                .get("user");
    }

    static String defaultDatabase(Driver driver) {
        try (var session = driver.session()) {
            return session.run("RETURN 1").consume().database().name();
        }
    }
}
