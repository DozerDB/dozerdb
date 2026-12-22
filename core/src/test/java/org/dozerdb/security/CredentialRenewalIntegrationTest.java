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

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import org.dozerdb.test.Rerun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokenManager;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.driver.exceptions.SecurityException;

/** A renewed access token serves later work; it never lengthens a transaction admitted under the old one. */
class CredentialRenewalIntegrationTest {
    private static final String ADMIN_PASSWORD = "renewal-admin-canary-123";

    /** The driver's supported renewal path: a manager whose current token changes between borrows. */
    private static final class Renewing implements AuthTokenManager {
        final AtomicReference<AuthToken> current;

        Renewing(String token) {
            current = new AtomicReference<>(AuthTokens.bearer(token));
        }

        @Override
        public CompletionStage<AuthToken> getToken() {
            return CompletableFuture.completedFuture(current.get());
        }

        @Override
        public boolean handleSecurityException(AuthToken authToken, SecurityException exception) {
            return false;
        }
    }

    private static String expiring(OidcAdmissionIntegrationTest.Provider provider, Instant expiry) throws Exception {
        var claims = new java.util.HashMap<>(SignedJWT.parse(provider.token("renewing-service", List.of("/db-service")))
                .getJWTClaimsSet()
                .toJSONObject());
        claims.put("exp", expiry.getEpochSecond());
        return provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID());
    }

    @Test
    void renewedTokenDoesNotExtendTheResultReleaseOfAnAdmittedTransaction(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a first batch released before the token expires",
                Duration.ofSeconds(8),
                run -> renewedTokenDoesNotExtendTheResultReleaseOfAnAdmittedTransaction(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void renewedTokenDoesNotExtendTheResultReleaseOfAnAdmittedTransaction(Path home, Rerun.Attempt run)
            throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN_PASSWORD + "'")
                        .consume();
            }
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(ChronoUnit.SECONDS);
            var beforeExpiry = run.before(expiry, "the first batch was not released before the token expired");
            var manager = new Renewing(expiring(provider, expiry));
            try (var driver = GraphDatabase.driver(server.boltURI(), manager)) {
                var received = new ArrayList<Long>();
                try (var admitted = driver.session(SessionConfig.builder()
                                .withDatabase("neo4j")
                                .withFetchSize(2)
                                .build());
                        var transaction = admitted.beginTransaction()) {
                    var result = transaction.run("UNWIND range(1001, 1006) AS x RETURN x");
                    received.add(result.next().get("x").asLong());
                    received.add(result.next().get("x").asLong());
                    // The first batch was released before expiry; a miss runs again.
                    beforeExpiry.met();
                    // Renewal: later borrows authenticate with a fresh token that outlives the first by far.
                    manager.current.set(AuthTokens.bearer(expiring(
                            provider, Instant.now().plus(run.lifetime()).plusSeconds(120))));
                    try (var renewed = driver.session(SessionConfig.forDatabase("neo4j"))) {
                        assertEquals(
                                1,
                                renewed.run("RETURN 1 AS one")
                                        .single()
                                        .get("one")
                                        .asInt());
                    }
                    while (!Instant.now().isAfter(expiry.plusSeconds(1))) Thread.sleep(50);
                    var refused = assertThrows(Neo4jException.class, () -> {
                        while (result.hasNext())
                            received.add(result.next().get("x").asLong());
                    });
                    assertEquals(List.of(1001L, 1002L), received);
                    // Either the release gate refused the next record, or the transaction monitor ended the
                    // transaction at the credential's deadline first; both as token-expired.
                    if (refused.getMessage().contains("OUTPUT_RELEASE_REFUSED"))
                        assertTrue(refused.getMessage().contains("earlier records released: 2"), refused.getMessage());
                    assertEquals("Neo.ClientError.Security.TokenExpired", refused.code());
                }
                // The renewed credential still serves new work after the old transaction ended.
                try (var later = driver.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            1, later.run("RETURN 1 AS one").single().get("one").asInt());
                }
            }
        }
    }

    /** A write staged before expiry is refused at commit after expiry, although a renewed token serves new work. */
    @Test
    void renewedTokenDoesNotExtendTheCommitOfAnAdmittedWriteTransaction(@TempDir Path home) throws Exception {
        Rerun.withLifetime(
                "a write staged before the token expires",
                Duration.ofSeconds(8),
                run -> renewedTokenDoesNotExtendTheCommitOfAnAdmittedWriteTransaction(
                        Files.createDirectories(home.resolve("attempt-" + run.number())), run));
    }

    private void renewedTokenDoesNotExtendTheCommitOfAnAdmittedWriteTransaction(Path home, Rerun.Attempt run)
            throws Exception {
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").group_to_role_mapping, "/db-service=editor")
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN_PASSWORD + "'")
                        .consume();
            }
            // Tokens are created as independent effects; create them first so the refused commit is the only effect.
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
                    var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                session.run("CREATE (n:Renewal:Renewed {staged: true}) DELETE n")
                        .consume();
            }
            // Token times are whole seconds: this is the instant the token expires.
            var expiry = Instant.now().plus(run.lifetime()).truncatedTo(ChronoUnit.SECONDS);
            var beforeExpiry = run.before(expiry, "the write was not staged before the token expired");
            var manager = new Renewing(expiring(provider, expiry));
            try (var driver = GraphDatabase.driver(server.boltURI(), manager)) {
                try (var admitted = driver.session(SessionConfig.forDatabase("neo4j"));
                        var transaction = admitted.beginTransaction()) {
                    transaction.run("CREATE (:Renewal {staged: true})").consume();
                    // The write was staged before expiry; a miss runs again.
                    beforeExpiry.met();
                    manager.current.set(AuthTokens.bearer(expiring(
                            provider, Instant.now().plus(run.lifetime()).plusSeconds(120))));
                    try (var renewed = driver.session(SessionConfig.forDatabase("neo4j"))) {
                        renewed.run("CREATE (:Renewed)").consume();
                    }
                    while (!Instant.now().isAfter(expiry.plusSeconds(1))) Thread.sleep(50);
                    var refused = assertThrows(Neo4jException.class, transaction::commit);
                    // The transaction monitor ends the open transaction at the credential's deadline; a commit
                    // that reaches the lease first is cancelled before any effect. Either way, token-expired.
                    assertEquals("Neo.ClientError.Security.TokenExpired", refused.code(), refused.getMessage());
                }
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
                    var session = admin.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        0,
                        session.run("MATCH (n:Renewal) RETURN count(n) AS n")
                                .single()
                                .get("n")
                                .asLong(),
                        "The refused commit leaves no effect");
                assertEquals(
                        1,
                        session.run("MATCH (n:Renewed) RETURN count(n) AS n")
                                .single()
                                .get("n")
                                .asLong(),
                        "The renewed credential commits new work");
            }
        }
    }
}
