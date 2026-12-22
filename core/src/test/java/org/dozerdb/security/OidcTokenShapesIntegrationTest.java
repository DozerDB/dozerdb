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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.SignedJWT;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;

/**
 * The token shapes other identity providers issue, presented by a real Bolt client to a server whose provider
 * accepts only the documented profile: an access token with header {@code typ} {@code at+jwt}, signed RS256 by a
 * key of the configured provider, with a lifetime of at most one hour. Each is refused with the documented error
 * and leaves one {@code AUTHENTICATION_FAILURE} line with reason {@code INVALID_TOKEN} in the security log; a token
 * the configured provider signed is told what to change, any other token gets the generic refusal.
 */
class OidcTokenShapesIntegrationTest {
    /** Neo4j's answer to a refused login ({@code BasicAuthentication}); it names nothing about the credential. */
    static final String GENERIC = "The client is unauthorized due to authentication failure.";
    /** The guidance a provider-signed token of another purpose or type receives. */
    static final String PURPOSE =
            "Unsupported authentication token: OIDC database credentials require access_token with signed at+jwt purpose and database-resource audience; ID-token credential mode is unsupported. Obtain a database access token; separate Browser ID-token display/session use remains allowed.";
    /** The guidance a provider-signed token valid for longer than one hour receives. */
    static final String LIFETIME =
            "Unsupported authentication token: OIDC database credentials may be valid for at most one hour: exp - iat must not exceed 3600 seconds. Configure an access-token lifetime of one hour or less at the provider.";

    @Test
    void otherProvidersTokenShapesAreRefusedWithTheDocumentedErrorAndASecurityLogLine(@TempDir Path home)
            throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            Map<String, Object> base = SignedJWT.parse(provider.token("neo4j", List.of("/db-service")))
                    .getJWTClaimsSet()
                    .toJSONObject();
            String kid = provider.key.getKeyID();
            var refused = new LinkedHashMap<String, Map.Entry<String, String>>();

            // Header types: an access token typed as a plain JWT (as many providers type theirs), no type at all,
            // the media-type spelling and another letter case of at+jwt. All signed by the configured provider.
            for (var type : new String[] {"JWT", null, "application/at+jwt", "AT+JWT"}) {
                var header = new LinkedHashMap<String, Object>();
                header.put("alg", "RS256");
                if (type != null) header.put("typ", type);
                header.put("kid", kid);
                refused.put(
                        "typ " + type,
                        Map.entry(
                                OidcAdmissionIntegrationTest.Provider.forged(
                                        header, base, provider.key.toRSAPrivateKey()),
                                PURPOSE));
            }

            // An OpenID Connect ID token for the same user, signed by the provider, even with the database audience.
            var id = new HashMap<>(base);
            id.put("typ", "ID");
            id.put("nonce", "shape-nonce");
            id.put("azp", "dozerdb-browser");
            id.put("auth_time", Instant.now().getEpochSecond());
            refused.put("ID token", Map.entry(provider.raw(id, JWSAlgorithm.RS256, "JWT", kid), PURPOSE));

            // Other signing algorithms. The RSA ones are signed with the provider's own key under its key ID.
            for (var algorithm : List.of(JWSAlgorithm.RS384, JWSAlgorithm.RS512, JWSAlgorithm.PS256))
                refused.put(algorithm.getName(), Map.entry(provider.raw(base, algorithm, "at+jwt", kid), GENERIC));
            var ec = new ECKeyGenerator(Curve.P_256).keyID("shape-ec-key").generate();
            var es256 = new com.nimbusds.jose.JWSObject(
                    new JWSHeader.Builder(JWSAlgorithm.ES256)
                            .type(new JOSEObjectType("at+jwt"))
                            .keyID(ec.getKeyID())
                            .build(),
                    new com.nimbusds.jose.Payload(base));
            es256.sign(new ECDSASigner(ec));
            refused.put("ES256", Map.entry(es256.serialize(), GENERIC));
            var hs256 = new LinkedHashMap<String, Object>();
            hs256.put("alg", "HS256");
            hs256.put("typ", "at+jwt");
            hs256.put("kid", kid);
            refused.put(
                    "HS256",
                    Map.entry(
                            OidcAdmissionIntegrationTest.Provider.hmac(
                                    hs256, base, "shape-shared-secret-of-32-bytes!".getBytes()),
                            GENERIC));
            refused.put(
                    "none",
                    Map.entry(
                            com.nimbusds.jose.util.Base64URL.encode("{\"alg\":\"none\",\"typ\":\"at+jwt\"}") + "."
                                    + com.nimbusds.jose.util.Base64URL.encode(
                                            new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(base))
                                    + ".",
                            GENERIC));

            // Lifetimes beyond one hour: one second more, and a day (another common provider default).
            long now = Instant.now().getEpochSecond();
            for (long lifetime : new long[] {3601, 86400}) {
                var claims = new HashMap<>(base);
                claims.put("iat", now);
                claims.put("exp", now + lifetime);
                refused.put(
                        "lifetime " + lifetime,
                        Map.entry(provider.raw(claims, JWSAlgorithm.RS256, "at+jwt", kid), LIFETIME));
            }

            int failures = 0;
            for (var entry : refused.entrySet()) {
                String shape = entry.getKey();
                try (var client = GraphDatabase.driver(
                        server.boltURI(), AuthTokens.bearer(entry.getValue().getKey()))) {
                    var refusal = assertThrows(Neo4jException.class, client::verifyConnectivity, shape);
                    assertEquals("Neo.ClientError.Security.Unauthorized", refusal.code(), shape);
                    assertEquals(entry.getValue().getValue(), refusal.getMessage(), shape);
                }
                int expected = ++failures;
                WaitLimit.until(
                        "the refusal of " + shape + " is in the security log",
                        () -> failureLines(log).size() >= expected,
                        log::textOrFailure);
                assertEquals(expected, failureLines(log).size(), shape + ":\n" + log.text());
            }
            assertTrue(
                    failureLines(log).stream().allMatch(line -> line.startsWith("ERROR")),
                    "A refused login is written at ERROR, as Neo4j writes it:\n" + log.text());

            // Control: the accepted profile at its bound, a lifetime of exactly one hour, logs in.
            var bound = new HashMap<>(base);
            bound.put("iat", now);
            bound.put("exp", now + 3600);
            try (var client = GraphDatabase.driver(
                            server.boltURI(),
                            AuthTokens.bearer(provider.raw(bound, JWSAlgorithm.RS256, "at+jwt", kid)));
                    var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        1, session.run("RETURN 1 AS one").single().get("one").asInt());
            }
            assertEquals(failures, failureLines(log).size(), log.text());
        }
    }

    /**
     * A refused Bolt login, native or OIDC, leaves exactly one event in the security log: the provider's
     * {@code AUTHENTICATION_FAILURE} with its reason. Bolt's own report of the refusal adds no second event, and
     * in particular no {@code AUTHORIZATION_DENIED}: no user was authenticated and no privilege was checked.
     */
    @Test
    void aRefusedBoltLoginWritesOneSecurityEventAndNoAuthorizationDenial(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            Map<String, Object> base = SignedJWT.parse(provider.token("neo4j", List.of("/db-service")))
                    .getJWTClaimsSet()
                    .toJSONObject();
            var header = new LinkedHashMap<String, Object>();
            header.put("alg", "RS256");
            header.put("typ", "JWT");
            header.put("kid", provider.key.getKeyID());
            var refusals = new LinkedHashMap<String, AuthToken>();
            refusals.put("native wrong password", AuthTokens.basic("neo4j", "not-the-password"));
            refusals.put("native unknown user", AuthTokens.basic("no-such-user", "not-the-password"));
            refusals.put("OIDC malformed token", AuthTokens.bearer("not-a-token"));
            refusals.put(
                    "OIDC provider-signed JWT type",
                    AuthTokens.bearer(OidcAdmissionIntegrationTest.Provider.forged(
                            header, base, provider.key.toRSAPrivateKey())));
            // The last refusal only marks the end: the events of every refusal before it are then in the log.
            refusals.put("end marker", AuthTokens.bearer("end-marker"));
            int refused = 0;
            for (var refusal : refusals.entrySet()) {
                try (var client = GraphDatabase.driver(server.boltURI(), refusal.getValue())) {
                    var failure = assertThrows(Neo4jException.class, client::verifyConnectivity, refusal.getKey());
                    assertTrue(failure.code().startsWith("Neo.ClientError.Security."), refusal.getKey());
                }
                int expected = ++refused;
                WaitLimit.until(
                        "the refusal of " + refusal.getKey() + " is in the security log",
                        () -> log.matching("action=AUTHENTICATION_FAILURE").size() >= expected,
                        log::textOrFailure);
            }

            // Events are written in the order they were raised, so whatever a refused login raised is written
            // before the next login's failure: the next event after each failure must be that next failure.
            var events = log.lines().stream()
                    .filter(line -> line.contains("action="))
                    .toList();
            var failures = new java.util.ArrayList<Integer>();
            for (int i = 0; i < events.size(); i++)
                if (events.get(i).contains("action=AUTHENTICATION_FAILURE")) failures.add(i);
            assertEquals(refusals.size(), failures.size(), log.text());
            for (int k = 0; k + 1 < failures.size(); k++)
                assertEquals(failures.get(k) + 1, failures.get(k + 1), "One event per refused login:\n" + log.text());
            assertEquals(List.of(), log.matching("action=AUTHORIZATION_DENIED"), log.text());
        }
    }

    /**
     * Refused logins never hide a later denial: after refused Bolt logins, a wrong current password in
     * {@code ALTER CURRENT USER SET PASSWORD}, which Neo4j reports to the security log without a context, is
     * written as exactly one {@code AUTHORIZATION_DENIED}, with the user and reason {@code INVALID_CREDENTIALS}.
     */
    @Test
    void aWrongCurrentPasswordAfterRefusedLoginsIsOneAuthorizationDenial(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                    var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO 'admin-password-123'")
                        .consume();
            }
            int refused = 0;
            for (var token : List.of(
                    AuthTokens.basic("neo4j", "not-the-password"),
                    AuthTokens.basic("no-such-user", "not-the-password"),
                    AuthTokens.bearer("not-a-token"))) {
                try (var client = GraphDatabase.driver(server.boltURI(), token)) {
                    assertThrows(Neo4jException.class, client::verifyConnectivity);
                }
                int expected = ++refused;
                WaitLimit.until(
                        "refusal " + expected + " is in the security log",
                        () -> log.matching("action=AUTHENTICATION_FAILURE").size() >= expected,
                        log::textOrFailure);
            }

            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "admin-password-123"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                var refusal = assertThrows(
                        Neo4jException.class,
                        () -> system.run("ALTER CURRENT USER SET PASSWORD FROM 'not-the-password'"
                                        + " TO 'other-password-123'")
                                .consume());
                // The client receives Neo4j's refusal unchanged.
                assertEquals("Neo.ClientError.Statement.ArgumentError", refusal.code(), refusal.toString());
                assertEquals(
                        "User 'neo4j' failed to alter their own password: Invalid principal or credentials.",
                        refusal.getMessage());
            }
            // A refusal after the denial: once its line is written, every event raised before it is too.
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer("end-marker"))) {
                assertThrows(Neo4jException.class, client::verifyConnectivity);
            }
            WaitLimit.until(
                    "the end marker is in the security log",
                    () -> log.matching("action=AUTHENTICATION_FAILURE").size() >= 4,
                    log::textOrFailure);
            var denials = log.matching("action=AUTHORIZATION_DENIED");
            assertEquals(1, denials.size(), log.text());
            String denial = denials.get(0);
            // Like every native denial raised through a context, the entry names the user, not the principal ID.
            for (String part : List.of("[neo4j:neo4j]", "reason=INVALID_CREDENTIALS", "provider=native"))
                assertTrue(denial.contains(part), part + " in " + denial);
            assertNoPassword(home, log, "not-the-password", "other-password-123", "admin-password-123");
        }
    }

    /**
     * A user who logged in through OIDC (written as {@code oidc-fixture:neo4j}) may not change a password with
     * {@code ALTER CURRENT USER SET PASSWORD}; the refusal is Neo4j's, and DozerDB records it as one
     * {@code AUTHORIZATION_DENIED} naming the user and the provider,
     * reason {@code NOT_NATIVELY_AUTHENTICATED}. Neo4j writes nothing to the security log for it.
     */
    @Test
    void anOidcUsersOwnPasswordChangeIsOneDenialNamingTheUser(@TempDir Path home) throws Exception {
        var log = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            try (var client = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.bearer(provider.token("neo4j", List.of("/db-service"))));
                    var system = client.session(SessionConfig.forDatabase("system"))) {
                var refusal = assertThrows(
                        Neo4jException.class,
                        () -> system.run(
                                        "ALTER CURRENT USER SET PASSWORD FROM 'old-password-123' TO 'new-password-123'")
                                .consume());
                assertEquals("Neo.ClientError.Security.Forbidden", refusal.code(), refusal.toString());
                assertEquals("`ALTER CURRENT USER` is not permitted.", refusal.getMessage());
            }
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer("end-marker"))) {
                assertThrows(Neo4jException.class, client::verifyConnectivity);
            }
            WaitLimit.until(
                    "the end marker is in the security log",
                    () -> !log.matching("action=AUTHENTICATION_FAILURE").isEmpty(),
                    log::textOrFailure);
            var denials = log.matching("action=AUTHORIZATION_DENIED");
            assertEquals(1, denials.size(), log.text());
            for (String part : List.of(
                    "[oidc-fixture:neo4j:oidc-fixture:neo4j]",
                    "reason=NOT_NATIVELY_AUTHENTICATED",
                    "provider=oidc-fixture")) assertTrue(denials.get(0).contains(part), part + " in " + denials.get(0));
            assertNoPassword(home, log, "old-password-123", "new-password-123");
        }
    }

    /**
     * No password is in the security log, its structured form or the server's debug log. Each must exist and hold
     * lines, so that a log written elsewhere cannot make the check pass.
     */
    private static void assertNoPassword(Path home, SecurityLogFile log, String... passwords) throws Exception {
        String security = log.text();
        String debug = log.debug();
        var structuredFile = home.resolve("logs").resolve("security.json");
        assertTrue(java.nio.file.Files.exists(structuredFile), structuredFile + " is written");
        String structured = java.nio.file.Files.readString(structuredFile);
        assertFalse(security.isBlank(), "security.log is written");
        assertFalse(structured.isBlank(), "security.json is written");
        assertFalse(debug.isBlank(), "debug.log is written");
        for (String password : passwords) {
            assertFalse(security.contains(password), "security.log holds a password");
            assertFalse(structured.contains(password), "security.json holds a password");
            assertFalse(debug.contains(password), "debug.log holds a password");
        }
    }

    private static List<String> failureLines(SecurityLogFile log) throws Exception {
        return log.matching("action=AUTHENTICATION_FAILURE", "reason=INVALID_TOKEN", "provider=oidc-fixture");
    }
}
