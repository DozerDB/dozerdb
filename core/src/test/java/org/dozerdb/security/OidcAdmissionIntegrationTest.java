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

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.dozerdb.test.Rerun;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.DozerDbPorts;
import org.neo4j.harness.Neo4jBuilder;

class OidcAdmissionIntegrationTest {
    private static final java.util.concurrent.ConcurrentHashMap<String, Captured> CAPTURED =
            new java.util.concurrent.ConcurrentHashMap<>();

    private record Captured(
            org.neo4j.graphdb.GraphDatabaseService service,
            org.neo4j.internal.kernel.api.security.SecurityContext context) {}

    public static class Capture {
        @org.neo4j.procedure.Context
        public org.neo4j.graphdb.GraphDatabaseService service;

        @org.neo4j.procedure.Context
        public org.neo4j.graphdb.Transaction transaction;

        @org.neo4j.procedure.Procedure(name = "oidc.captureRead", mode = org.neo4j.procedure.Mode.READ)
        public void captureRead(@org.neo4j.procedure.Name("key") String key) {
            capture(key);
        }

        @org.neo4j.procedure.Procedure(name = "oidc.capture", mode = org.neo4j.procedure.Mode.WRITE)
        public void capture(@org.neo4j.procedure.Name("key") String key) {
            CAPTURED.put(
                    key,
                    new Captured(
                            service,
                            ((org.neo4j.kernel.impl.coreapi.InternalTransaction) transaction).securityContext()));
        }
    }

    @Test
    void capturedExternalContextRebindsTargetPolicyWithoutChangingQualifiedIdentity(@TempDir Path home)
            throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=external_source")
                        .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("oidc.*"))
                        .withProcedure(Capture.class)
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                for (var statement : List.of(
                        "CREATE DATABASE other",
                        "CREATE DATABASE allowed",
                        "CREATE ROLE external_source",
                        "GRANT ACCESS ON DATABASE * TO external_source",
                        "GRANT WRITE ON GRAPH neo4j TO external_source",
                        "GRANT WRITE ON GRAPH allowed TO external_source"))
                    system.run(statement).consume();
                try (var external = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.bearer(provider.token("neo4j", List.of("/db-service"))));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("CALL oidc.capture($key)", java.util.Map.of("key", key))
                            .consume();
                }
                var captured = CAPTURED.remove(key);
                assertNotNull(captured);
                var identity = ((CredentialProvenance) captured.context()).authenticatedIdentity();
                assertTrue(identity.principalId().startsWith("oidc:"));
                try (var source = captured.service().beginTx()) {
                    source.createNode();
                    source.commit();
                }
                var other = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                        server.databaseManagementService().database("other");
                try (var child = other.beginTransaction(
                        org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, captured.context())) {
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, child::createNode);
                }
                var allowed = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                        server.databaseManagementService().database("allowed");
                try (var child = allowed.beginTransaction(
                        org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, captured.context())) {
                    assertEquals("allowed", child.securityContext().database());
                    assertSame(identity, ((CredentialProvenance) child.securityContext()).authenticatedIdentity());
                    assertEquals(
                            ((PolicyProvenance) captured.context()).policyRevision(),
                            ((PolicyProvenance) child.securityContext()).policyRevision());
                    child.createNode();
                    child.commit();
                }
                for (var database : List.of("neo4j", "other", "allowed")) {
                    try (var graph = admin.session(SessionConfig.forDatabase(database))) {
                        assertEquals(
                                database.equals("other") ? 0 : 1,
                                graph.run("MATCH (n) RETURN count(n) AS count")
                                        .single()
                                        .get("count")
                                        .asInt());
                    }
                }
            }
        } finally {
            CAPTURED.remove(key);
        }
    }

    @Test
    void capturedExternalContextRefusesAStalePolicySnapshot(@TempDir Path home) throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=external_source")
                        .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("oidc.*"))
                        .withProcedure(Capture.class)
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                for (var statement : List.of(
                        "CREATE ROLE external_source",
                        "GRANT ACCESS ON DATABASE neo4j TO external_source",
                        "GRANT WRITE ON GRAPH neo4j TO external_source"))
                    system.run(statement).consume();
                String token = provider.token("neo4j", List.of("/db-service"));
                try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("CALL oidc.capture($key)", java.util.Map.of("key", key))
                            .consume();
                }
                var captured = CAPTURED.remove(key);
                assertNotNull(captured);
                try (var source = captured.service().beginTx()) {
                    source.createNode();
                    source.commit();
                }
                system.run("REVOKE WRITE ON GRAPH neo4j FROM external_source").consume();
                assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, () -> {
                    try (var ignored = captured.service().beginTx()) {}
                });
                try (var fresh = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = fresh.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1,
                            graph.run("RETURN 1 AS value").single().get("value").asInt());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(
                                            Neo4jException.class,
                                            () -> graph.run("CREATE ()").consume())
                                    .code());
                }
                try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1,
                            graph.run("MATCH (n) RETURN count(n) AS count")
                                    .single()
                                    .get("count")
                                    .asInt());
                }
            }
        } finally {
            CAPTURED.remove(key);
        }
    }

    @Test
    void capturedExternalContextCannotDeriveAfterItsCredentialDeadline(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a captured context before and after its credential's deadline",
                Duration.ofSeconds(15),
                run -> capturedExternalContextCannotDeriveAfterItsCredentialDeadline(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void capturedExternalContextCannotDeriveAfterItsCredentialDeadline(Path home, Rerun.Attempt run)
            throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("oidc.*"))
                        .withProcedure(Capture.class)
                        .build()) {
            var claims =
                    new java.util.HashMap<>(SignedJWT.parse(provider.token("external_reader", List.of("/db-service")))
                            .getJWTClaimsSet()
                            .toJSONObject());
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            var beforeExpiry =
                    run.before(expiry, "the capture and its first use did not come before the token expired");
            claims.put("exp", expiry.getEpochSecond());
            String token = provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID());
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("CALL oidc.capture($key)", java.util.Map.of("key", key))
                        .consume();
            }
            var captured = CAPTURED.remove(key);
            assertNotNull(captured);
            var identity = ((CredentialProvenance) captured.context()).authenticatedIdentity();
            try (var control = captured.service().beginTx();
                    var result = control.execute("RETURN 1 AS value")) {
                assertEquals(1, ((Number) result.next().get("value")).intValue());
            }
            // The capture and its use before the deadline came before real token expiry; a miss runs again.
            beforeExpiry.met();
            while (System.nanoTime() - identity.credentialDeadlineNanos() < 0) Thread.sleep(10);
            // Refused as an expired credential, the status clients renew on.
            assertThrows(org.neo4j.graphdb.security.AuthTokenExpiredException.class, () -> {
                try (var ignored = captured.service().beginTx()) {}
            });
        } finally {
            CAPTURED.remove(key);
        }
    }

    @Test
    void externalReadRestrictionSurvivesTwoTargetDatabaseRebindings(@TempDir Path home) throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=editor")
                        .withConfig(GraphDatabaseSettings.procedure_unrestricted, List.of("oidc.*"))
                        .withProcedure(Capture.class)
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE DATABASE other").consume();
                try (var external = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.bearer(provider.token("neo4j", List.of("/db-service"))));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"));
                        var permitted = external.session(SessionConfig.forDatabase("other"))) {
                    permitted.run("CREATE ()").consume();
                    graph.run("CALL oidc.captureRead($key)", java.util.Map.of("key", key))
                            .consume();
                }
                var captured = CAPTURED.remove(key);
                assertNotNull(captured);
                var identity = ((CredentialProvenance) captured.context()).authenticatedIdentity();
                var other = (org.neo4j.kernel.internal.GraphDatabaseAPI)
                        server.databaseManagementService().database("other");
                var source = (org.neo4j.kernel.internal.GraphDatabaseAPI) server.defaultDatabaseService();
                try (var child = other.beginTransaction(
                        org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, captured.context())) {
                    assertEquals("other", child.securityContext().database());
                    assertSame(identity, ((CredentialProvenance) child.securityContext()).authenticatedIdentity());
                    assertThrows(org.neo4j.graphdb.security.AuthorizationViolationException.class, child::createNode);
                    try (var rows = child.execute("MATCH (n) RETURN count(n) AS count")) {
                        assertEquals(1, ((Number) rows.next().get("count")).intValue());
                    }
                    try (var descendant = source.beginTransaction(
                            org.neo4j.kernel.api.KernelTransaction.Type.EXPLICIT, child.securityContext())) {
                        assertEquals("neo4j", descendant.securityContext().database());
                        assertSame(
                                identity,
                                ((CredentialProvenance) descendant.securityContext()).authenticatedIdentity());
                        assertThrows(
                                org.neo4j.graphdb.security.AuthorizationViolationException.class,
                                descendant::createNode);
                    }
                }
                for (var database : List.of("neo4j", "other")) {
                    try (var graph = admin.session(SessionConfig.forDatabase(database))) {
                        assertEquals(
                                database.equals("other") ? 1 : 0,
                                graph.run("MATCH (n) RETURN count(n) AS count")
                                        .single()
                                        .get("count")
                                        .asInt());
                    }
                }
            }
        } finally {
            CAPTURED.remove(key);
        }
    }

    /**
     * An external principal's open transaction outlives policy changes that concern only other users and roles,
     * and ends when a change concerns the roles its groups select, a role created under a selected name and any
     * auth provider link included.
     */
    @Test
    void anExternalTransactionEndsOnlyWhenAPolicyChangeConcernsItsSelectedRolesOrALink(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping,
                                "/db-service=external_writer;/db-later=later_role")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var control = admin.session(SessionConfig.forDatabase("neo4j"))) {
                for (var statement : List.of(
                        "CREATE ROLE external_writer",
                        "GRANT ACCESS ON DATABASE neo4j TO external_writer",
                        "GRANT MATCH {*} ON GRAPH neo4j TO external_writer",
                        "GRANT WRITE ON GRAPH neo4j TO external_writer"))
                    system.run(statement).consume();
                control.run("CREATE (n:OidcScoped) DELETE n").consume();
                String token = provider.token("external_writer", List.of("/db-service", "/db-later"));
                try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                    try (var active = graph.beginTransaction()) {
                        active.run("CREATE (:OidcScoped)").consume();
                        for (var statement : List.of(
                                "CREATE USER bystander SET PASSWORD 'bystander-password-123' CHANGE NOT REQUIRED",
                                "ALTER USER bystander SET PASSWORD 'bystander-password-456' CHANGE NOT REQUIRED",
                                "CREATE ROLE unrelated",
                                "GRANT WRITE ON GRAPH neo4j TO unrelated",
                                "GRANT ROLE external_writer TO bystander",
                                "REVOKE ROLE external_writer FROM bystander",
                                "DROP ROLE unrelated",
                                "DROP USER bystander")) system.run(statement).consume();
                        active.run("CREATE (:OidcScoped)").consume();
                        active.commit();
                    }
                    assertEquals(
                            2,
                            control.run("MATCH (n:OidcScoped) RETURN count(n) AS count")
                                    .single()
                                    .get("count")
                                    .asInt());
                    for (var concerning : List.of(
                            "CREATE ROLE later_role",
                            "CREATE USER linked SET AUTH 'oidc-fixture' {SET ID 'someone-else'}",
                            "RENAME ROLE later_role TO renamed_role",
                            "DENY MATCH {*} ON GRAPH neo4j NODES Hidden TO PUBLIC",
                            "GRANT CREATE USER ON DBMS TO external_writer",
                            "DROP ROLE external_writer")) {
                        try (var active = graph.beginTransaction()) {
                            active.run("CREATE (:OidcScoped)").consume();
                            system.run(concerning).consume();
                            var refused = assertThrows(
                                    Neo4jException.class,
                                    () -> {
                                        active.run("CREATE (:OidcScoped)").consume();
                                        active.commit();
                                    },
                                    concerning);
                            assertEquals("Neo.ClientError.Security.AuthorizationExpired", refused.code(), concerning);
                        }
                    }
                }
                assertEquals(
                        2,
                        control.run("MATCH (n:OidcScoped) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        }
    }

    /**
     * A linked local user's open transaction outlives a role revoked from another user, and ends when the linked
     * user loses a native role, although its provider group still maps to another role.
     */
    @Test
    void aLinkedLocalUsersOpenTransactionEndsWhenTheUserLosesANativeRole(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = OidcIdentityMappingIntegrationTest.localUsers(provider, List.of("native", "oidc-fixture"))
                        .build();
                var admin = OidcIdentityMappingIntegrationTest.admin(server);
                var system = admin.session(SessionConfig.forDatabase("system"));
                var control = admin.session(SessionConfig.forDatabase("neo4j"))) {
            OidcIdentityMappingIntegrationTest.seed(admin);
            for (var statement : List.of(
                    "CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}",
                    "GRANT ROLE editor TO jake",
                    "CREATE USER bystander SET PASSWORD 'bystander-password-123' CHANGE NOT REQUIRED",
                    "GRANT ROLE editor TO bystander")) system.run(statement).consume();
            String token = provider.token("jake-idp-id", List.of("/db-service"));
            try (var linked = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var graph = linked.session(SessionConfig.forDatabase("neo4j"))) {
                try (var active = graph.beginTransaction()) {
                    active.run("MATCH (n:OidcProbe) SET n.step = 1").consume();
                    system.run("REVOKE ROLE editor FROM bystander").consume();
                    active.run("MATCH (n:OidcProbe) SET n.step = 2").consume();
                    active.commit();
                }
                try (var active = graph.beginTransaction()) {
                    active.run("MATCH (n:OidcProbe) SET n.step = 3").consume();
                    system.run("REVOKE ROLE editor FROM jake").consume();
                    var refused = assertThrows(Neo4jException.class, () -> {
                        active.run("MATCH (n:OidcProbe) SET n.step = 4").consume();
                        active.commit();
                    });
                    assertEquals("Neo.ClientError.Security.AuthorizationExpired", refused.code());
                }
            }
            assertEquals(
                    2,
                    control.run("MATCH (n:OidcProbe) RETURN n.step AS step")
                            .single()
                            .get("step")
                            .asInt());
        }
    }

    /**
     * A policy change ordered between an external principal's work and its final commit permission refuses that
     * commit when the change concerns the role the principal's group selects, and lets it commit when the change
     * concerns another user only.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource(
            delimiter = '|',
            value = {
                "GRANT ROLE external_writer TO bystander|false",
                "DENY WRITE ON GRAPH neo4j TO external_writer|true"
            })
    void aChangeOrderedBeforeAnExternalCommitPermissionRefusesItOnlyWhenItConcernsTheSelectedRole(
            String change, boolean concerns, @TempDir Path home) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var observer = new AuthorizationLifecycle() {
            public void initialized(AuthorizationLease lease) {}

            public void beforeCommitPermission(AuthorizationLease lease) {
                // Only an external principal acts under a provider-qualified name, which contains ':'.
                if (!lease.origin().executingUser().contains(":") || !armed.compareAndSet(true, false)) return;
                entered.countDown();
                try {
                    if (!release.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("Commit permission barrier timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        };
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var provider = new Provider(home);
                var server = observed(provider, observer)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=external_writer")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var control = admin.session(SessionConfig.forDatabase("neo4j"))) {
                for (var statement : List.of(
                        "CREATE ROLE external_writer",
                        "GRANT ACCESS ON DATABASE neo4j TO external_writer",
                        "GRANT MATCH {*} ON GRAPH neo4j TO external_writer",
                        "GRANT WRITE ON GRAPH neo4j TO external_writer",
                        "CREATE USER bystander SET PASSWORD 'bystander-password-123' CHANGE NOT REQUIRED"))
                    system.run(statement).consume();
                control.run("CREATE (n:OidcOrdered) DELETE n").consume();
                String token = provider.token("external_writer", List.of("/db-service"));
                var work = executor.submit(() -> {
                    try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                            var graph = external.session(SessionConfig.forDatabase("neo4j"));
                            var active = graph.beginTransaction()) {
                        active.run("CREATE (:OidcOrdered)").consume();
                        armed.set(true);
                        active.commit();
                    }
                    return null;
                });
                try {
                    assertTrue(entered.await(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                    system.run(change).consume();
                } finally {
                    release.countDown();
                }
                if (concerns) {
                    var refused = assertThrows(
                            java.util.concurrent.ExecutionException.class,
                            () -> work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
                    // A commit refused at its final permission did not enter storage commit, and says so. The policy
                    // change ended it, so it is answered as a transaction the server ended beforehand.
                    var cause = assertInstanceOf(Neo4jException.class, refused.getCause());
                    assertEquals("Neo.ClientError.Security.AuthorizationExpired", cause.code(), cause.getMessage());
                    assertTrue(cause.getMessage().contains("CANCELLED_BEFORE_EFFECT"), cause.getMessage());
                } else work.get(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(
                        concerns ? 0 : 1,
                        control.run("MATCH (n:OidcOrdered) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test
    void policyPublicationRetiresAnActiveExternalTransactionBeforeItsCommit(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=external_writer")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var control = admin.session(SessionConfig.forDatabase("neo4j"))) {
                for (var statement : List.of(
                        "CREATE ROLE external_writer",
                        "GRANT ACCESS ON DATABASE neo4j TO external_writer",
                        "GRANT MATCH {*} ON GRAPH neo4j TO external_writer",
                        "GRANT WRITE ON GRAPH neo4j TO external_writer"))
                    system.run(statement).consume();
                // The label token exists beforehand; this principal has no token-creation right.
                control.run("CREATE (n:OidcActive) DELETE n").consume();
                String token = provider.token("external_writer", List.of("/db-service"));
                try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                    var active = graph.beginTransaction();
                    active.run("CREATE (:OidcActive)").consume();
                    system.run("REVOKE WRITE ON GRAPH neo4j FROM external_writer")
                            .consume();
                    var refused = assertThrows(Neo4jException.class, () -> {
                        active.run("CREATE (:OidcActive)").consume();
                        active.commit();
                    });
                    assertEquals("Neo.ClientError.Security.AuthorizationExpired", refused.code());
                    active.close();
                }
                assertEquals(
                        0,
                        control.run("MATCH (n:OidcActive) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                try (var fresh = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = fresh.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            0,
                            graph.run("MATCH (n:OidcActive) RETURN count(n) AS count")
                                    .single()
                                    .get("count")
                                    .asInt());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(
                                            Neo4jException.class,
                                            () -> graph.run("CREATE (:OidcActive)")
                                                    .consume())
                                    .code());
                }
            }
        }
    }

    @Test
    void admittedExternalTransactionCannotOutliveItsCredentialDeadline(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a transaction admitted before its credential's deadline",
                Duration.ofSeconds(15),
                run -> admittedExternalTransactionCannotOutliveItsCredentialDeadline(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void admittedExternalTransactionCannotOutliveItsCredentialDeadline(Path home, Rerun.Attempt run)
            throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=external_writer")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"));
                    var control = admin.session(SessionConfig.forDatabase("neo4j"))) {
                for (var statement : List.of(
                        "CREATE ROLE external_writer",
                        "GRANT ACCESS ON DATABASE neo4j TO external_writer",
                        "GRANT MATCH {*} ON GRAPH neo4j TO external_writer",
                        "GRANT WRITE ON GRAPH neo4j TO external_writer"))
                    system.run(statement).consume();
                control.run("CREATE (n:OidcDeadline) DELETE n").consume();
                var claims = new java.util.HashMap<>(
                        SignedJWT.parse(provider.token("external_writer", List.of("/db-service")))
                                .getJWTClaimsSet()
                                .toJSONObject());
                // Token times are whole seconds: this is the instant the token expires.
                var expiry = Instant.now().plus(run.lifetime()).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
                var beforeExpiry = run.before(expiry, "the transaction was not admitted before the token expired");
                claims.put("exp", expiry.getEpochSecond());
                String token = provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID());
                try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = external.session(SessionConfig.forDatabase("neo4j"))) {
                    var active = graph.beginTransaction();
                    active.run("CREATE (:OidcDeadline)").consume();
                    // The transaction was admitted before real expiry; a miss runs again.
                    beforeExpiry.met();
                    while (!Instant.now().isAfter(expiry.plusSeconds(1))) Thread.sleep(50);
                    var refused = assertThrows(Neo4jException.class, () -> {
                        active.run("CREATE (:OidcDeadline)").consume();
                        active.commit();
                    });
                    // The admitted transaction ends as token-expired, the category drivers renew on.
                    assertEquals("Neo.ClientError.Security.TokenExpired", refused.code());
                    active.close();
                    // A later transaction of the same driver is refused the same way.
                    try (var later = external.session(SessionConfig.forDatabase("neo4j"))) {
                        var again = assertThrows(
                                Neo4jException.class,
                                () -> later.run("RETURN 1").consume());
                        assertEquals("Neo.ClientError.Security.TokenExpired", again.code());
                    }
                }
                assertEquals(
                        0,
                        control.run("MATCH (n:OidcDeadline) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
            }
        }
    }

    @Test
    void externalOperationalActionKeepsIssuerQualifiedAttribution(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            String token = provider.token("neo4j", List.of("/db-admin"));
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var session = external.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("CALL db.clearQueryCaches()").consume();
                log.await("action=db.clearQueryCaches");
                var event = log.actionEvents().stream()
                        .filter(e -> "db.clearQueryCaches".equals(e.get("action")))
                        .findFirst()
                        .orElseThrow();
                assertEquals("COMPLETED", event.get("outcome"));
                assertEquals("oidc-fixture", event.get("provider"));
                assertTrue(String.valueOf(event.get("principalId")).startsWith("oidc:"));
                assertEquals(event.get("principalId"), event.get("authenticatedPrincipalId"));
                // The username claim equals the native administrator's name; the identity acts under its
                // provider-qualified name, never the administrator's.
                assertEquals("oidc-fixture:neo4j", event.get("executingUser"));
                assertFalse(event.toString().contains(token));
                for (var part : token.split("\\.")) assertFalse(event.toString().contains(part));
                assertFalse(log.text().contains(token));
            }
        }
    }

    @Test
    void untrustedRedirectedMismatchedOrUnavailableKeySourcesFailClosed(@TempDir Path home) throws Exception {
        var settings = new OidcSettings("fixture");
        var untrusted = Files.createDirectory(home.resolve("untrusted"));
        try (var provider = new Provider(home);
                var other = new Provider(untrusted)) {
            String token = provider.token("neo4j", List.of("/db-service"));
            // The same harness admits the token through trusted same-origin discovery.
            try (var server = withoutKeySource(provider)
                            .withConfig(settings.well_known_discovery_uri, provider.issuer() + "/discovery-good")
                            .build();
                    var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1,
                        session.run("RETURN 1 AS value").single().get("value").asInt());
            }
            var refusals = new java.util.LinkedHashMap<String, Neo4jBuilder>();
            refusals.put("untrusted certificate", configured(provider).withConfig(settings.ca_bundle, other.ca));
            refusals.put(
                    "redirected key endpoint",
                    withoutKeySource(provider).withConfig(settings.jwks_uri, provider.issuer() + "/redirected-jwks"));
            refusals.put(
                    "discovery for another issuer",
                    withoutKeySource(provider)
                            .withConfig(
                                    settings.well_known_discovery_uri, provider.issuer() + "/discovery-other-issuer"));
            refusals.put(
                    "discovery naming another origin",
                    withoutKeySource(provider)
                            .withConfig(
                                    settings.well_known_discovery_uri, provider.issuer() + "/discovery-other-origin"));
            refusals.put("unavailable provider", configured(provider));
            for (var entry : refusals.entrySet()) {
                if (entry.getKey().equals("unavailable provider")) provider.close();
                try (var server = entry.getValue().build()) {
                    for (var auth : List.of(
                            AuthTokens.bearer(token),
                            AuthTokens.custom("", token, "oidc-fixture", "bearer", java.util.Map.of()))) {
                        try (var client = GraphDatabase.driver(server.boltURI(), auth)) {
                            var refused =
                                    assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey());
                            // A provider that cannot establish key trust is an outage, also while a retry is
                            // throttled; it is never reported as an invalid client credential.
                            assertEquals(
                                    "Neo.TransientError.Security.AuthProviderFailed", refused.code(), entry.getKey());
                            // The client learns no endpoint, certificate or transport detail.
                            for (var internal :
                                    List.of("localhost", "https:", "jwks", "PKIX", "certificate", "SSL", "discovery"))
                                assertFalse(
                                        String.valueOf(refused.getMessage()).contains(internal),
                                        entry.getKey() + " exposes " + internal);
                        }
                    }
                    // Native authentication is a separate path: it neither rescues nor is broken by the provider.
                    try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                            var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                        system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                                .consume();
                    }
                }
            }
            assertEquals(0, provider.alternateRequests.get(), "discovery must not move key trust to another origin");
            assertEquals(0, provider.forbiddenRequests.get());
        }
    }

    @Test
    void groupsSelectOnlyExistingRolesAndAnExplicitMapDisablesSameNameAssociation(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home)) {
            // Explicit map: neither a group named like a powerful role nor an unmapped group selects a role.
            try (var server = configured(provider).build()) {
                try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                        var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                    system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                            .consume();
                }
                try (var admin = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                        var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                        var system = admin.session(SessionConfig.forDatabase("system"))) {
                    graph.run("CREATE (:OidcProbe {value: 42})").consume();
                    var before = system.run("SHOW ROLES YIELD role RETURN role ORDER BY role")
                            .list(r -> r.get("role").asString());
                    String token = provider.token("external_unmapped", List.of("admin", "reader", "/unmapped"));
                    try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                            var read = external.session(SessionConfig.forDatabase("neo4j"));
                            var administration = external.session(SessionConfig.forDatabase("system"))) {
                        // The common PUBLIC policy admits the connection but reveals no data.
                        assertEquals(
                                0,
                                read.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                        .list()
                                        .size());
                        for (var denied : List.of(
                                (Runnable) () -> read.run("CREATE (:OidcProbe)").consume(),
                                () -> administration
                                        .run("CREATE ROLE oidc_escalated")
                                        .consume(),
                                () -> administration.run("SHOW USERS").consume()))
                            assertEquals(
                                    "Neo.ClientError.Security.Forbidden",
                                    assertThrows(Neo4jException.class, denied::run)
                                            .code());
                    }
                    assertEquals(
                            before,
                            system.run("SHOW ROLES YIELD role RETURN role ORDER BY role")
                                    .list(r -> r.get("role").asString()));
                    assertEquals(
                            1,
                            graph.run("MATCH (n:OidcProbe) RETURN count(n) AS count")
                                    .single()
                                    .get("count")
                                    .asInt());
                }
            }
            // No map: a verified group associates an existing role of that name and creates nothing.
            try (var server = withoutGroupMap(provider)
                    .withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks")
                    .build()) {
                try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                        var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                    system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                            .consume();
                }
                try (var admin = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                        var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                        var system = admin.session(SessionConfig.forDatabase("system"))) {
                    graph.run("CREATE (:OidcProbe {value: 42})").consume();
                    var before = system.run("SHOW ROLES YIELD role RETURN role ORDER BY role")
                            .list(r -> r.get("role").asString());
                    String token = provider.token("external_reader", List.of("reader", "oidc_ghost_role"));
                    try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                            var read = external.session(SessionConfig.forDatabase("neo4j"));
                            var administration = external.session(SessionConfig.forDatabase("system"))) {
                        assertEquals(
                                42,
                                read.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                        .single()
                                        .get("value")
                                        .asInt());
                        for (var denied : List.of(
                                (Runnable) () -> read.run("CREATE (:OidcProbe)").consume(),
                                () -> administration
                                        .run("CREATE ROLE oidc_escalated")
                                        .consume()))
                            assertEquals(
                                    "Neo.ClientError.Security.Forbidden",
                                    assertThrows(Neo4jException.class, denied::run)
                                            .code());
                    }
                    assertEquals(
                            before,
                            system.run("SHOW ROLES YIELD role RETURN role ORDER BY role")
                                    .list(r -> r.get("role").asString()));
                }
            }
        }
    }

    @Test
    void externalPrincipalCannotImpersonateANativeAccount(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            for (var groups : List.of(List.of("/db-admin"), List.of("/db-service"))) {
                String token = provider.token("external_operator", groups);
                try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    try (var impersonating = external.session(SessionConfig.builder()
                            .withDatabase("system")
                            .withImpersonatedUser("neo4j")
                            .build())) {
                        var refused = assertThrows(
                                Neo4jException.class,
                                () -> impersonating
                                        .run("CREATE ROLE oidc_impersonated")
                                        .consume(),
                                groups.toString());
                        assertEquals("Neo.ClientError.Security.Forbidden", refused.code(), groups.toString());
                    }
                    // The refusal does not disturb the principal's own admitted identity.
                    try (var own = external.session(SessionConfig.forDatabase("neo4j"))) {
                        assertEquals(
                                1,
                                own.run("RETURN 1 AS value")
                                        .single()
                                        .get("value")
                                        .asInt());
                    }
                }
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'oidc_impersonated' RETURN role")
                                .list()
                                .size());
            }
        }
    }

    @Test
    void mixedChainsRequireExplicitProviderAndNeverFallbackAfterExternalFailure(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home)) {
            var second = new OidcSettings("second");
            try (var server = configured(provider)
                    .withConfig(
                            DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture", "oidc-second"))
                    .withConfig(
                            DozerDbSettings.authorization_providers, List.of("native", "oidc-fixture", "oidc-second"))
                    .withConfig(second.issuer, provider.issuer())
                    .withConfig(second.audience, List.of("dozerdb"))
                    .withConfig(second.jwks_uri, provider.issuer() + "/jwks")
                    .withConfig(second.ca_bundle, provider.ca)
                    .withConfig(second.username_claim, "preferred_username")
                    .withConfig(second.group_to_role_mapping, "/db-service=reader")
                    .build()) {
                String token = provider.token("neo4j", List.of("/db-service"));
                try (var ambiguous = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertThrows(Neo4jException.class, ambiguous::verifyConnectivity);
                }
                for (var realm : List.of("oidc-fixture", "oidc-second")) {
                    try (var selected = GraphDatabase.driver(
                                    server.boltURI(),
                                    AuthTokens.custom("", token, realm, "bearer", java.util.Map.of()));
                            var session = selected.session(SessionConfig.forDatabase("neo4j"))) {
                        assertEquals(
                                1,
                                session.run("RETURN 1 AS value")
                                        .single()
                                        .get("value")
                                        .asInt());
                        assertThrows(
                                Neo4jException.class,
                                () -> session.run("CREATE (:NoEscalation)").consume());
                    }
                }
                for (var auth : List.of(
                        AuthTokens.custom("", token, "oidc-unknown", "bearer", java.util.Map.of()),
                        AuthTokens.custom("neo4j", "neo4j", "oidc-fixture", "basic", java.util.Map.of()),
                        AuthTokens.custom("neo4j", "neo4j", "oidc-unknown", "basic", java.util.Map.of()))) {
                    try (var denied = GraphDatabase.driver(server.boltURI(), auth)) {
                        assertThrows(Neo4jException.class, denied::verifyConnectivity);
                    }
                }
            }
        }
    }

    @Test
    void malformedAndInvalidSignedCredentialsNeverAcquireDatabaseAuthority(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider).build()) {
            var base = SignedJWT.parse(provider.token("neo4j", List.of("/db-service")))
                    .getJWTClaimsSet()
                    .toJSONObject();
            var cases = new java.util.LinkedHashMap<String, String>();
            cases.put("opaque", "opaque-token-canary");
            cases.put("malformed", "a.b.c");
            cases.put("oversized", "a".repeat(16385));
            for (String field : List.of("iss", "aud", "sub", "iat", "exp", "preferred_username", "groups")) {
                var claims = new java.util.HashMap<>(base);
                claims.remove(field);
                cases.put(
                        "missing " + field,
                        provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            }
            var invalid = new java.util.LinkedHashMap<String, Object>();
            invalid.put("iss", provider.issuer() + "/other");
            invalid.put("aud", List.of("another-resource"));
            invalid.put("sub", List.of("wrong-shape"));
            invalid.put("preferred_username", "bad\nidentity");
            invalid.put("iat", Instant.now().plusSeconds(60).getEpochSecond());
            invalid.put("exp", Instant.now().minusSeconds(1).getEpochSecond());
            invalid.put("nbf", Instant.now().plusSeconds(60).getEpochSecond());
            invalid.put("groups", List.of("/db-service", "/db-service"));
            for (var entry : invalid.entrySet()) {
                var claims = new java.util.HashMap<>(base);
                claims.put(entry.getKey(), entry.getValue());
                cases.put(
                        "invalid " + entry.getKey(),
                        provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            }
            for (var entry : java.util.Map.<String, Object>of(
                            "fractional expiry", 1.25, "string expiry", "9999999999", "null expiry", "null")
                    .entrySet()) {
                var claims = new java.util.HashMap<>(base);
                claims.put("exp", entry.getKey().equals("null expiry") ? null : entry.getValue());
                cases.put(entry.getKey(), provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            }
            var overlong = new java.util.HashMap<>(base);
            overlong.put("exp", Instant.now().plusSeconds(4000).getEpochSecond());
            cases.put(
                    "overlong lifetime", provider.raw(overlong, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            var groupShape = new java.util.HashMap<>(base);
            groupShape.put("groups", 7);
            cases.put("group number", provider.raw(groupShape, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            var oversizedGroups = new java.util.HashMap<>(base);
            oversizedGroups.put(
                    "groups",
                    java.util.stream.IntStream.range(0, 129)
                            .mapToObj(i -> "group" + i)
                            .toList());
            cases.put(
                    "oversized groups",
                    provider.raw(oversizedGroups, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID()));
            cases.put("ID header", provider.raw(base, JWSAlgorithm.RS256, "JWT", provider.key.getKeyID()));
            cases.put("wrong algorithm", provider.raw(base, JWSAlgorithm.RS384, "at+jwt", provider.key.getKeyID()));
            cases.put("unknown key", provider.raw(base, JWSAlgorithm.RS256, "at+jwt", "unknown"));
            var remoteHeader = new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .type(new JOSEObjectType("at+jwt"))
                    .keyID(provider.key.getKeyID())
                    .jwkURL(java.net.URI.create(provider.issuer() + "/forbidden"))
                    .build();
            var remote = new com.nimbusds.jose.JWSObject(remoteHeader, new com.nimbusds.jose.Payload(base));
            remote.sign(new RSASSASigner(provider.key));
            cases.put("token-header endpoint", remote.serialize());
            cases.put(
                    "none algorithm",
                    com.nimbusds.jose.util.Base64URL.encode("{\"alg\":\"none\",\"typ\":\"at+jwt\"}") + "."
                            + com.nimbusds.jose.util.Base64URL.encode(
                                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(base))
                            + ".");
            var valid = provider.token("neo4j", List.of("/db-service"));
            cases.put("wrong signature", Provider.alteredSignature(valid));
            String duplicate = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(base)
                    .replaceFirst("\\{", "{\"exp\":1,");
            var duplicateJwt = new com.nimbusds.jose.JWSObject(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .type(new JOSEObjectType("at+jwt"))
                            .keyID(provider.key.getKeyID())
                            .build(),
                    new com.nimbusds.jose.Payload(duplicate));
            duplicateJwt.sign(new RSASSASigner(provider.key));
            cases.put("duplicate security claim", duplicateJwt.serialize());
            // Algorithm confusion: HS256 keyed with the provider's published RSA public key.
            var confusedHeader = new java.util.LinkedHashMap<String, Object>();
            confusedHeader.put("alg", "HS256");
            confusedHeader.put("typ", "at+jwt");
            confusedHeader.put("kid", provider.key.getKeyID());
            for (var keyBytes : java.util.Map.of(
                            "DER",
                            provider.key.toRSAPublicKey().getEncoded(),
                            "PEM",
                            ("-----BEGIN PUBLIC KEY-----\n"
                                            + java.util.Base64.getMimeEncoder(64, new byte[] {'\n'})
                                                    .encodeToString(provider.key
                                                            .toRSAPublicKey()
                                                            .getEncoded())
                                            + "\n-----END PUBLIC KEY-----\n")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .entrySet())
                cases.put(
                        "HMAC keyed with the " + keyBytes.getKey() + " public key",
                        Provider.hmac(confusedHeader, base, keyBytes.getValue()));
            // Key material or criticality named by the token itself, each otherwise validly signed.
            var selfDescribed = new java.util.LinkedHashMap<String, Object>();
            selfDescribed.put("x5u", provider.issuer() + "/forbidden");
            selfDescribed.put("jwk", provider.key.toPublicJWK().toJSONObject());
            selfDescribed.put(
                    "x5c", List.of(java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(provider.der))));
            selfDescribed.put("crit", List.of("exp"));
            for (var entry : selfDescribed.entrySet()) {
                var header = new java.util.LinkedHashMap<String, Object>();
                header.put("alg", "RS256");
                header.put("typ", "at+jwt");
                header.put("kid", provider.key.getKeyID());
                header.put(entry.getKey(), entry.getValue());
                cases.put(entry.getKey() + " header", Provider.forged(header, base, provider.key.toRSAPrivateKey()));
            }
            assertEquals(37, cases.size());
            for (var entry : cases.entrySet()) {
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(entry.getValue()))) {
                    var refused = assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey());
                    // Every case is a client error, never the transient provider-outage category. All but
                    // one are a verdict on the credential; the oversized credential exceeds the connector's
                    // own bound for an unauthenticated message and is refused before any provider sees it.
                    assertEquals(
                            entry.getKey().equals("oversized")
                                    ? "Neo.ClientError.Request.Invalid"
                                    : "Neo.ClientError.Security.Unauthorized",
                            refused.code(),
                            entry.getKey());
                    // Only the provider-signed token of the wrong purpose is told how to migrate.
                    assertEquals(
                            entry.getKey().equals("ID header"),
                            String.valueOf(refused.getMessage()).contains("access_token"),
                            entry.getKey());
                }
            }
            assertEquals(0, provider.forbiddenRequests.get(), "token header must not select a network endpoint");
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(valid));
                    var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1,
                        session.run("RETURN 1 AS value").single().get("value").asInt());
            }
        }
    }

    @Test
    void externalDenialEventsRetainTheSelectedProviderWithoutCredentialMaterial(@TempDir Path home) throws Exception {
        var log = home.resolve("events.json");
        var xml = securityEventLog(home, log);
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build()) {
            var token = provider.token("external-canary-name", List.of("/db-service"));
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var graph = client.session(SessionConfig.forDatabase("neo4j"))) {
                assertThrows(
                        Neo4jException.class,
                        () -> graph.run("CREATE (:ExternalDenied)").consume());
            }
            var denied = securityEvent(log, "oidc-fixture", "AUTHORIZATION_DENIED");
            assertEquals("oidc-fixture", denied.path("dozerdb").path("provider").asText());
            assertTrue(denied.path("dozerdb").path("principalId").asText().startsWith("oidc:"));
            var authentication = securityEvent(log, "oidc-fixture", "AUTHENTICATION_SUCCESS");
            assertEquals(
                    "oidc-fixture",
                    authentication.path("dozerdb").path("provider").asText());
            assertTrue(authentication
                    .path("dozerdb")
                    .path("effectiveRoles")
                    .toString()
                    .contains("reader"));
            assertFalse(authentication
                    .path("dozerdb")
                    .path("effectiveRoles")
                    .toString()
                    .contains("admin"));
            assertTrue(denied.path("dozerdb").path("effectiveRoles").toString().contains("reader"));
            // An identity without a local user is named by its provider and username claim.
            for (var event : List.of(authentication, denied))
                for (var field : List.of("authenticatedUser", "executingUser"))
                    assertEquals(
                            "oidc-fixture:external-canary-name",
                            event.path("dozerdb").path(field).asText(),
                            field);
            assertFalse(Files.readString(log).contains(token));
        }
    }

    @Test
    void externalPolicyMutationKeepsIssuerQualifiedAuditIdentity(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new Provider(home);
                var server = configured(provider)
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var external = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.bearer(provider.token("neo4j", List.of("/db-admin"))));
                    var system = external.session(SessionConfig.forDatabase("system"))) {
                system.run("CREATE ROLE oidc_attributed_role").consume();
                // The role creation is the latest committed policy change in the security log.
                var event = log.policyEvents().getLast();
                assertEquals("oidc-fixture", event.get("provider"));
                assertTrue(String.valueOf(event.get("principalId")).startsWith("oidc:"));
                assertEquals(event.get("principalId"), event.get("authenticatedPrincipalId"));
            }
        }
    }

    /**
     * External identities are not stored, so they cannot stand in for a native administrator: while native users
     * can log in, an administrator from the identity provider cannot remove the last one. Where the native
     * provider is not an authentication provider no native user can log in, and the guard has nothing to keep.
     */
    @Test
    void anExternalAdministratorRemovesTheLastNativeAdministratorOnlyWhereNativeLoginIsOff(@TempDir Path home)
            throws Exception {
        var mapping = new OidcSettings("fixture").group_to_role_mapping;
        try (var provider = new Provider(home)) {
            try (var server = configured(provider)
                            .withConfig(mapping, "/db-service=reader;/db-admin=admin")
                            .build();
                    var external = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.bearer(provider.token("operator", List.of("/db-admin"))));
                    var system = external.session(SessionConfig.forDatabase("system"))) {
                for (var statement : List.of("DROP USER neo4j", "ALTER USER neo4j SET STATUS SUSPENDED")) {
                    var refused = assertThrows(
                            org.neo4j.driver.exceptions.Neo4jException.class,
                            () -> system.run(statement).consume(),
                            statement);
                    assertTrue(refused.code().startsWith("Neo.ClientError."), refused.code());
                    assertTrue(refused.getMessage().contains("no active native administrator"), refused.getMessage());
                }
                system.run("CREATE ROLE still_administered").consume();
            }
            try (var server = configured(provider)
                            .withConfig(DozerDbSettings.authentication_providers, List.of("oidc-fixture"))
                            .withConfig(DozerDbSettings.authorization_providers, List.of("oidc-fixture"))
                            .withConfig(mapping, "/db-service=reader;/db-admin=admin")
                            .build();
                    var external = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.bearer(provider.token("operator", List.of("/db-admin"))));
                    var system = external.session(SessionConfig.forDatabase("system"))) {
                system.run("DROP USER neo4j").consume();
                assertEquals(
                        0,
                        system.run("SHOW USERS YIELD user WHERE user = 'neo4j' RETURN user")
                                .list()
                                .size());
            }
        }
    }

    @Test
    void purposeGuidanceIsGivenOnlyForATokenSignedByTheConfiguredProvider(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider).build()) {
            var base = SignedJWT.parse(provider.token("neo4j", List.of("/db-service")))
                    .getJWTClaimsSet()
                    .toJSONObject();
            var foreign = new RSAKeyGenerator(2048).keyID("fixture-key").generate();
            var cases = new java.util.LinkedHashMap<String, String>();
            for (var kid : List.of(provider.key.getKeyID(), "unknown")) {
                var header = new java.util.LinkedHashMap<String, Object>();
                header.put("alg", "RS256");
                header.put("typ", "JWT");
                header.put("kid", kid);
                cases.put("foreign signature, key ID " + kid, Provider.forged(header, base, foreign.toRSAPrivateKey()));
            }
            String signed = provider.raw(base, JWSAlgorithm.RS256, "JWT", provider.key.getKeyID());
            int signature = signed.lastIndexOf('.') + 1;
            cases.put("altered signature", Provider.alteredSignature(signed));
            cases.put("signature removed", signed.substring(0, signature));
            for (var entry : cases.entrySet()) {
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(entry.getValue()))) {
                    var refused = assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey());
                    assertEquals("Neo.ClientError.Security.Unauthorized", refused.code(), entry.getKey());
                    String message = String.valueOf(refused.getMessage());
                    for (var guidance : List.of("access_token", "ID-token", "at+jwt"))
                        assertFalse(message.contains(guidance), entry.getKey() + " receives guidance: " + message);
                }
            }
            // Control: the same header and claims signed by the provider are told to migrate.
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(signed))) {
                var refused = assertThrows(Neo4jException.class, client::verifyConnectivity);
                assertEquals("Neo.ClientError.Security.Unauthorized", refused.code());
                assertTrue(refused.getMessage().contains("access_token"), refused.getMessage());
            }
        }
    }

    @Test
    void httpBearerReachesTheSameAdmissionWithTheMappedRoleOnly(@TempDir Path home) throws Exception {
        var events = home.resolve("security.json");
        var debug = home.resolve("debug.log");
        var xml = home.resolve("logs.xml");
        Files.writeString(xml, """
            <Configuration status="ERROR"><Appenders>
              <File name="Security" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File>
              <File name="Debug" fileName="%s"><PatternLayout pattern="%%c %%m%%n"/></File>
            </Appenders><Loggers><Root level="DEBUG"><AppenderRef ref="Debug"/></Root>
              <Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Security"/></Logger>
            </Loggers></Configuration>
            """.formatted(events, debug));
        try (var provider = new Provider(home);
                var server = oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader")
                        .withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, xml)
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                    var client = java.net.http.HttpClient.newHttpClient()) {
                graph.run("CREATE (:OidcProbe {value: 42})").consume();
                String token = provider.token("neo4j", List.of("/db-service"));
                String altered = Provider.alteredSignature(token);
                var read = http(client, server.httpURI(), true, token, "MATCH (n:OidcProbe) RETURN n.value AS value");
                assertEquals(200, read.statusCode(), read.body());
                assertTrue(read.body().contains("42"), read.body());
                assertFalse(read.body().contains("Neo.ClientError"), read.body());
                var write = http(client, server.httpURI(), true, token, "CREATE (:HttpBearerDenied)");
                assertTrue(write.body().contains("Neo.ClientError.Security.Forbidden"), write.body());
                var forged = http(client, server.httpURI(), true, altered, "RETURN 1");
                assertEquals(401, forged.statusCode());
                var opaque = http(client, server.httpURI(), true, "opaque-http-canary-123", "RETURN 1");
                assertEquals(401, opaque.statusCode());
                // An expired token is a plain invalid credential over HTTP: 401, never a server error.
                String expired = provider.token(
                        "independent-service",
                        "neo4j",
                        List.of("/db-service"),
                        provider.key,
                        Instant.now().minusSeconds(5));
                var stale = http(client, server.httpURI(), true, expired, "RETURN 1");
                assertEquals(401, stale.statusCode(), stale.body());
                assertEquals(
                        0,
                        graph.run("MATCH (n:HttpBearerDenied) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                // Events are written asynchronously: wait for the last kind the requests above produce.
                WaitLimit.until("the denial and the failed authentication are in the security log", () -> {
                    var written = Files.readString(events);
                    return written.contains("AUTHORIZATION_DENIED") && written.contains("AUTHENTICATION_FAILURE");
                });
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                var records = new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                for (var line : Files.readAllLines(events)) if (!line.isBlank()) records.add(mapper.readTree(line));
                for (var action : List.of("AUTHENTICATION_SUCCESS", "AUTHORIZATION_DENIED", "AUTHENTICATION_FAILURE"))
                    assertTrue(
                            records.stream()
                                    .anyMatch(e -> e.path("source").asText().startsWith("http:")
                                            && e.path("dozerdb")
                                                    .path("action")
                                                    .asText()
                                                    .equals(action)
                                            && e.path("dozerdb")
                                                    .path("provider")
                                                    .asText()
                                                    .equals("oidc-fixture")),
                            action);
                String retained = Files.readString(events) + Files.readString(debug);
                for (var response : List.of(read, write, forged, opaque, stale)) retained += response.body();
                for (var secret : List.of(token, altered, "opaque-http-canary-123", expired)) {
                    assertFalse(retained.contains(secret), "credential retained");
                    for (var part : secret.split("\\."))
                        assertFalse(retained.contains(part), "credential segment retained");
                }
            }
        }
    }

    /** The Query API sends the bearer scheme capitalised, as the HTTP header names it. */
    @Test
    void queryApiBearerReachesTheSameAdmissionWithTheMappedRoleOnly(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader")
                        .withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                    var client = java.net.http.HttpClient.newHttpClient()) {
                graph.run("CREATE (:OidcProbe {value: 42})").consume();
                String token = provider.token("neo4j", List.of("/db-service"));
                var read = http(client, server.httpURI(), false, token, "MATCH (n:OidcProbe) RETURN n.value AS value");
                assertTrue(read.statusCode() < 300, read.statusCode() + " " + read.body());
                assertTrue(read.body().contains("42"), read.body());
                var write = http(client, server.httpURI(), false, token, "CREATE (:HttpBearerDenied)");
                assertTrue(write.body().contains("Neo.ClientError.Security.Forbidden"), write.body());
                var opaque = http(client, server.httpURI(), false, "opaque-http-canary-123", "RETURN 1");
                assertEquals(401, opaque.statusCode());
                assertEquals(
                        0,
                        graph.run("MATCH (n:HttpBearerDenied) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asInt());
                for (var response : List.of(read, write, opaque)) {
                    assertFalse(response.body().contains(token), "credential echoed");
                }
            }
        }
    }

    /** One bearer request to the transactional endpoint or the Query API. */
    private static java.net.http.HttpResponse<String> http(
            java.net.http.HttpClient client, java.net.URI base, boolean transactional, String bearer, String statement)
            throws Exception {
        var request = transactional
                ? java.util.Map.of("statements", List.of(java.util.Map.of("statement", statement)))
                : java.util.Map.of("statement", statement);
        String body = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(request);
        var path = transactional ? "db/neo4j/tx/commit" : "db/neo4j/query/v2";
        return client.send(
                java.net.http.HttpRequest.newBuilder(base.resolve(path))
                        .header("Authorization", "Bearer " + bearer)
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    /** The separate routing listener refuses every client, a valid access token and native Basic alike. */
    @Test
    void theRoutingListenerRefusesValidTokensAndNativeLogins(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader")
                        .withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks")
                        .build()) {
            var routing = java.net.URI.create("bolt://localhost:" + DozerDbPorts.routingPort(server));
            String token = provider.token("neo4j", List.of("/db-service"));
            try (var bolt = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var session = bolt.session(SessionConfig.forDatabase("neo4j"))) {
                // Positive control: the same token reads on the Bolt connector.
                assertEquals(
                        1, session.run("RETURN 1 AS one").single().get("one").asInt());
            }
            for (var auth : List.of(AuthTokens.bearer(token), AuthTokens.basic("neo4j", "neo4j"))) {
                try (var driver = GraphDatabase.driver(routing, auth);
                        var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    var refusal = assertThrows(
                            Neo4jException.class, () -> session.run("RETURN 1").consume());
                    assertEquals("Neo.ClientError.Security.Unauthorized", refusal.code(), refusal.getMessage());
                    assertTrue(refusal.getMessage().contains("routing connector"), refusal.getMessage());
                    assertFalse(refusal.getMessage().contains(token), "credential echoed");
                }
            }
        }
    }

    @Test
    void signedIdPurposeCannotSubstituteEvenWithResourceAudience(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider).build()) {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder()
                    .issuer(provider.issuer())
                    .audience("dozerdb")
                    .subject("id-subject")
                    .claim("preferred_username", "neo4j")
                    .claim("groups", List.of("/db-service"))
                    .claim("typ", "ID")
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(120)))
                    .build();
            String token = provider.sign(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .type(new JOSEObjectType("at+jwt"))
                            .keyID(provider.key.getKeyID())
                            .build(),
                    claims);
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                assertTrue(
                        assertThrows(Neo4jException.class, client::verifyConnectivity, "signed ID-purpose substitution")
                                .getMessage()
                                .contains("access_token"));
            }
        }
    }

    @Test
    void verifiedServiceReadsThroughRealRoleAndCannotWriteOrAdminister(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = configured(provider).build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'oidc-admin-canary-123'")
                        .consume();
            }
            try (var admin =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "oidc-admin-canary-123"));
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                graph.run("CREATE (:OidcProbe {value: 42})").consume();
                // Matching a powerful native username must not associate this independent subject.
                String token = provider.token("neo4j", List.of("/db-service"));
                try (var service = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var read = service.session(SessionConfig.forDatabase("neo4j"));
                        var deniedAdmin = service.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            42,
                            read.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                    .single()
                                    .get("value")
                                    .asInt());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(
                                            Neo4jException.class,
                                            () -> read.run("MATCH (n:OidcProbe) SET n.value = 99")
                                                    .consume())
                                    .code());
                    assertEquals(
                            "Neo.ClientError.Security.Forbidden",
                            assertThrows(
                                            Neo4jException.class,
                                            () -> deniedAdmin
                                                    .run("CREATE ROLE oidc_escalated")
                                                    .consume())
                                    .code());
                }
                assertEquals(
                        42,
                        graph.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                .single()
                                .get("value")
                                .asInt());
                assertEquals(
                        0,
                        system.run("SHOW ROLES YIELD role WHERE role = 'oidc_escalated' RETURN role")
                                .list()
                                .size());
            }
        }
    }

    /** Writes a logging configuration that sends security events to {@code log} as JSON lines; returns its path. */
    static Path securityEventLog(Path home, Path log) throws java.io.IOException {
        var xml = home.resolve("logging.xml");
        Files.writeString(xml, """
            <Configuration status="ERROR"><Appenders><File name="Events" fileName="%s"><JsonTemplateLayout eventTemplateUri="classpath:org/neo4j/logging/StructuredJsonLayout.json"/></File></Appenders><Loggers><Root level="OFF"/><Logger name="SecurityLogger" level="INFO" additivity="false"><AppenderRef ref="Events"/></Logger></Loggers></Configuration>
            """.formatted(log));
        return xml;
    }

    /** The first security event of this provider with this action, awaited for up to the {@link WaitLimit}. */
    static com.fasterxml.jackson.databind.JsonNode securityEvent(Path log, String provider, String action)
            throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var found = new com.fasterxml.jackson.databind.JsonNode[1];
        WaitLimit.until("a " + provider + " " + action + " event is written", () -> {
            if (Files.exists(log))
                for (var line : Files.readAllLines(log)) {
                    if (line.isBlank()) continue;
                    var event = mapper.readTree(line);
                    var fields = event.path("dozerdb");
                    if (fields.path("provider").asText().equals(provider)
                            && fields.path("action").asText().equals(action)) {
                        found[0] = event;
                        return true;
                    }
                }
            return false;
        });
        return found[0];
    }

    static Neo4jBuilder configured(Provider provider) {
        return withoutKeySource(provider).withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks");
    }

    static Neo4jBuilder withoutKeySource(Provider provider) {
        return withoutGroupMap(provider)
                .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader");
    }

    /** A configured provider on a server that reports every lease's lifecycle to {@code lifecycle}. */
    static Neo4jBuilder observed(Provider provider, AuthorizationLifecycle lifecycle) {
        var builder = new org.neo4j.harness.internal.DozerDbInProcessNeo4jBuilder() {
            @Override
            protected org.neo4j.dbms.api.DatabaseManagementService createNeo(
                    org.neo4j.configuration.Config config, org.neo4j.graphdb.facade.ExternalDependencies dependencies) {
                var extra = dependencies.dependencies() == null
                        ? new org.neo4j.collection.Dependencies()
                        : new org.neo4j.collection.Dependencies(dependencies.dependencies());
                extra.satisfyDependency(lifecycle);
                return super.createNeo(
                        config,
                        org.neo4j.graphdb.facade.GraphDatabaseDependencies.newDependencies(dependencies)
                                .dependencies(extra));
            }
        }.withDisabledServer();
        return oidc(builder, provider).withConfig(new OidcSettings("fixture").jwks_uri, provider.issuer() + "/jwks");
    }

    static Neo4jBuilder withoutGroupMap(Provider provider) {
        return oidc(DozerDbBuilders.newInProcessBuilder().withDisabledServer(), provider);
    }

    static Neo4jBuilder oidc(Neo4jBuilder builder, Provider provider) {
        var settings = new OidcSettings("fixture");
        return builder.withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture"))
                .withConfig(DozerDbSettings.authorization_providers, List.of("native", "oidc-fixture"))
                .withConfig(settings.issuer, provider.issuer())
                .withConfig(settings.audience, List.of("dozerdb"))
                .withConfig(settings.ca_bundle, provider.ca)
                .withConfig(settings.username_claim, "preferred_username")
                .withConfig(settings.groups_claim, "groups");
    }

    /** Controlled HTTPS provider supplements Keycloak; keys/claims are test-only and never logged. */
    static final class Provider implements AutoCloseable {
        final HttpsServer server;
        final HttpsServer alternate;
        final java.util.concurrent.atomic.AtomicInteger alternateRequests =
                new java.util.concurrent.atomic.AtomicInteger();
        final Path ca;
        final Path der;
        final java.util.concurrent.atomic.AtomicInteger forbiddenRequests =
                new java.util.concurrent.atomic.AtomicInteger();
        final RSAKey key = new RSAKeyGenerator(2048).keyID("fixture-key").generate();
        /** The key set {@code /jwks} publishes; tests rotate or withdraw keys by replacing it. */
        final java.util.concurrent.atomic.AtomicReference<List<RSAKey>> published =
                new java.util.concurrent.atomic.AtomicReference<>(List.of(key));
        /** Every request {@code /jwks} received, answered or not. */
        final java.util.concurrent.atomic.AtomicInteger jwksRequests = new java.util.concurrent.atomic.AtomicInteger();
        /** While set, {@code /jwks} answers 503: the provider's key endpoint is unavailable. */
        volatile boolean jwksUnavailable;
        /** While set and not released, {@code /jwks} does not answer: the provider's key endpoint is slow. */
        private volatile KeyHold jwksHold;

        /**
         * Makes {@code /jwks} wait, from now on, until the test releases the returned hold. A request the endpoint has
         * received then stays unanswered for as long as the test needs, so what a test observes meanwhile happened
         * without the key endpoint's answer, however slow the machine is. Closing the provider releases it.
         */
        KeyHold holdKeys() {
            var hold = new KeyHold();
            jwksHold = hold;
            return hold;
        }

        /** Waits, at most the {@link WaitLimit}, until {@code /jwks} has received {@code count} requests. */
        void awaitKeyRequests(int count) {
            WaitLimit.until(
                    "the key endpoint has received " + count + " requests",
                    () -> jwksRequests.get() >= count,
                    () -> "no key fetch started: " + jwksRequests.get() + " requests");
        }

        Provider(Path directory) throws Exception {
            var store = directory.resolve("provider.p12");
            ca = directory.resolve("provider-ca.pem");
            tool(
                    "-genkeypair",
                    "-alias",
                    "fixture",
                    "-keyalg",
                    "RSA",
                    "-keysize",
                    "2048",
                    "-dname",
                    "CN=localhost",
                    "-validity",
                    "2",
                    "-ext",
                    "bc:c=ca:true",
                    "-ext",
                    "SAN=dns:localhost",
                    "-keystore",
                    store.toString(),
                    "-storepass",
                    "fixture-password",
                    "-storetype",
                    "PKCS12");
            tool(
                    "-exportcert",
                    "-rfc",
                    "-alias",
                    "fixture",
                    "-keystore",
                    store.toString(),
                    "-storepass",
                    "fixture-password",
                    "-file",
                    ca.toString());
            der = directory.resolve("provider-ca.der");
            tool(
                    "-exportcert",
                    "-alias",
                    "fixture",
                    "-keystore",
                    store.toString(),
                    "-storepass",
                    "fixture-password",
                    "-file",
                    der.toString());
            var keys = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(store)) {
                keys.load(input, "fixture-password".toCharArray());
            }
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, "fixture-password".toCharArray());
            var tls = SSLContext.getInstance("TLS");
            tls.init(managers.getKeyManagers(), null, null);
            server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls));
            server.createContext("/jwks", exchange -> {
                jwksRequests.incrementAndGet();
                var hold = jwksHold;
                if (hold != null) hold.await();
                if (jwksUnavailable) {
                    exchange.sendResponseHeaders(503, -1);
                    exchange.close();
                    return;
                }
                var current = published.get().stream()
                        .map(publishedKey -> (com.nimbusds.jose.jwk.JWK) publishedKey.toPublicJWK())
                        .toList();
                byte[] body = new JWKSet(current).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.createContext("/redirected-jwks", exchange -> {
                exchange.getResponseHeaders().add("Location", issuer() + "/jwks");
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            // A second listener with the same trusted certificate and keys: only its origin differs.
            alternate = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
            alternate.setHttpsConfigurator(new HttpsConfigurator(tls));
            alternate.createContext("/jwks", exchange -> {
                alternateRequests.incrementAndGet();
                byte[] body =
                        new JWKSet(key.toPublicJWK()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            alternate.start();
            discovery("/discovery-good", issuer(), issuer() + "/jwks");
            discovery("/discovery-other-issuer", issuer() + "/other", issuer() + "/jwks");
            discovery(
                    "/discovery-other-origin",
                    issuer(),
                    "https://localhost:" + alternate.getAddress().getPort() + "/jwks");
            server.createContext("/forbidden", exchange -> {
                forbiddenRequests.incrementAndGet();
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            });
            server.start();
        }

        String issuer() {
            return "https://localhost:" + server.getAddress().getPort();
        }

        private void discovery(String path, String issuer, String jwks) {
            server.createContext(path, exchange -> {
                byte[] body = new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsBytes(java.util.Map.of("issuer", issuer, "jwks_uri", jwks));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        }

        String token(String username, List<String> groups) throws Exception {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder()
                    .issuer(issuer())
                    .audience("dozerdb")
                    .subject("independent-service")
                    .claim("preferred_username", username)
                    .claim("groups", groups)
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(120)))
                    .build();
            return sign(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .type(new JOSEObjectType("at+jwt"))
                            .keyID(key.getKeyID())
                            .build(),
                    claims);
        }

        /**
         * A profile-conforming access token for {@code subject}, signed by {@code signer}: issued now, or a
         * minute before an expiry that has already passed.
         */
        String token(String subject, String username, List<String> groups, RSAKey signer, Instant expiry)
                throws Exception {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder()
                    .issuer(issuer())
                    .audience("dozerdb")
                    .subject(subject)
                    .claim("preferred_username", username)
                    .claim("groups", groups)
                    .issueTime(Date.from(expiry.isAfter(now) ? now : expiry.minusSeconds(60)))
                    .expirationTime(Date.from(expiry))
                    .build();
            var jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .type(new JOSEObjectType("at+jwt"))
                            .keyID(signer.getKeyID())
                            .build(),
                    claims);
            jwt.sign(new RSASSASigner(signer));
            return jwt.serialize();
        }

        String sign(JWSHeader header, JWTClaimsSet claims) throws Exception {
            var jwt = new SignedJWT(header, claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        }

        String raw(java.util.Map<String, Object> claims, JWSAlgorithm algorithm, String type, String kid)
                throws Exception {
            var jwt = new com.nimbusds.jose.JWSObject(
                    new JWSHeader.Builder(algorithm)
                            .type(new JOSEObjectType(type))
                            .keyID(kid)
                            .build(),
                    new com.nimbusds.jose.Payload(
                            new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(claims)));
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        }

        /**
         * The token with the first character of its signature replaced by another letter, never by the same letter
         * in the other case: an HTTP connection may match a header against an earlier one without regard to case,
         * so a case-only change would not reach the signature check at all.
         */
        static String alteredSignature(String token) {
            int signature = token.lastIndexOf('.') + 1;
            char replacement = Character.toUpperCase(token.charAt(signature)) == 'A' ? 'B' : 'A';
            return token.substring(0, signature) + replacement + token.substring(signature + 1);
        }

        /** A compact JWS with exactly this header, RS256-signed by {@code signer}; no library decides its shape. */
        static String forged(
                java.util.Map<String, Object> header,
                java.util.Map<String, Object> claims,
                java.security.PrivateKey signer)
                throws Exception {
            String input = signingInput(header, claims);
            var signature = java.security.Signature.getInstance("SHA256withRSA");
            signature.initSign(signer);
            signature.update(input.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return input + "."
                    + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
        }

        /** A compact JWS with exactly this header, authenticated with HMAC-SHA256 under {@code secret}. */
        static String hmac(java.util.Map<String, Object> header, java.util.Map<String, Object> claims, byte[] secret)
                throws Exception {
            String input = signingInput(header, claims);
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256"));
            return input + "."
                    + java.util.Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(mac.doFinal(input.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        }

        private static String signingInput(java.util.Map<String, Object> header, java.util.Map<String, Object> claims)
                throws Exception {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
            return encoder.encodeToString(mapper.writeValueAsBytes(header)) + "."
                    + encoder.encodeToString(mapper.writeValueAsBytes(claims));
        }

        static void tool(String... arguments) throws Exception {
            var command = new java.util.ArrayList<String>();
            command.add(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
            command.addAll(List.of(arguments));
            var process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            assertTrue(process.waitFor(WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS), "keytool deadline");
            assertEquals(0, process.exitValue(), "keytool exit");
        }

        @Override
        public void close() {
            var hold = jwksHold;
            if (hold != null) hold.release();
            server.stop(0);
            alternate.stop(0);
        }
    }

    /** The key endpoint held by a test ({@link Provider#holdKeys}). */
    static final class KeyHold {
        private final java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);

        /** Whether the key endpoint is still held: no request it received since the hold began was answered. */
        boolean held() {
            return released.getCount() > 0;
        }

        /** Lets the key endpoint answer the requests it holds and every later one. */
        void release() {
            released.countDown();
        }

        /** A held step is held for twice the wait limit, so that every wait made while it is held ends first. */
        private void await() {
            try {
                released.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** What a held key endpoint's window says when the product's own request deadline passed under the hold. */
    static final String HELD_PAST_REQUEST_DEADLINE =
            "the product's request deadline passed while the test held the key endpoint";

    /**
     * How many threads the validator has parked: logins waiting for another caller's key fetch. The thread that
     * fetches waits in the HTTPS client, not in the validator, and is not counted.
     */
    static long loginsWaitingForKeys() {
        return Thread.getAllStackTraces().entrySet().stream()
                .filter(thread -> thread.getKey().getState() == Thread.State.TIMED_WAITING
                        || thread.getKey().getState() == Thread.State.WAITING)
                .filter(thread -> {
                    for (var frame : thread.getValue()) {
                        String type = frame.getClassName();
                        if (type.startsWith("java.") || type.startsWith("jdk.") || type.startsWith("sun.")) continue;
                        return type.equals(OidcTokenValidator.class.getName());
                    }
                    return false;
                })
                .count();
    }

    /**
     * Waits until {@code count} logins are waiting in the validator for the key fetch in progress, or one of the
     * {@code logins} has ended (which the caller then judges).
     */
    static void awaitLoginsWaitingForKeys(int count, List<? extends java.util.concurrent.Future<?>> logins) {
        WaitLimit.until(
                count + " logins wait for the key fetch in progress",
                () -> loginsWaitingForKeys() >= count || logins.stream().anyMatch(java.util.concurrent.Future::isDone),
                () -> loginsWaitingForKeys() + " waiting");
    }
}
