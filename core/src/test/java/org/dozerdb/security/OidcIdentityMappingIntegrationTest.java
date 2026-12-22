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
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.dozerdb.security.OidcAdmissionIntegrationTest.Provider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilder;

/**
 * Provider boundaries and explicit identity mapping, observed through real Bolt clients against the real kernel,
 * policy store and a controlled HTTPS provider.
 */
class OidcIdentityMappingIntegrationTest {
    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";
    private static final String FORBIDDEN = "Neo.ClientError.Security.Forbidden";
    private static final String PROVIDER_FAILED = "Neo.TransientError.Security.AuthProviderFailed";
    private static final String ADMIN_PASSWORD = "oidc-admin-canary-123";
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @Test
    void basicWithAnExplicitProviderRealmIsTheSameAccessTokenAdmissionAndNeverANativeAttempt(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            try (var admin = admin(server)) {
                seed(admin);
            }
            String token = provider.token("neo4j", List.of("/db-service"));
            // The migration envelope: Basic, the provider named by the realm, the access token as credentials.
            // The principal field never selects or names the identity.
            for (var principal : List.of("", "neo4j", "someone-else")) {
                try (var client =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.basic(principal, token, "oidc-fixture"))) {
                    assertMappedReaderOnly(client, principal);
                }
            }
            // Basic without a realm on a server that also accepts native passwords is native only: the token
            // is checked as a password, refused, and never retried as a token.
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", token))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
            // A native password under the provider realm is a provider failure, never a native login.
            try (var client =
                    GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD, "oidc-fixture"))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
        }
    }

    @Test
    void basicWithoutARealmReachesTheOnlyConfiguredProviderOfAnExternalOnlyChain(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home)) {
            try (var server = externalOnly(provider).build()) {
                String token = provider.token("external_reader", List.of("/db-service"));
                for (var auth : List.of(AuthTokens.basic("external_reader", token), AuthTokens.bearer(token))) {
                    try (var client = GraphDatabase.driver(server.boltURI(), auth)) {
                        try (var session = client.session(SessionConfig.forDatabase("neo4j"))) {
                            assertEquals(
                                    1,
                                    session.run("RETURN 1 AS value")
                                            .single()
                                            .get("value")
                                            .asInt());
                            assertEquals(
                                    FORBIDDEN,
                                    assertThrows(
                                                    Neo4jException.class,
                                                    () -> session.run("CREATE (:NoEscalation)")
                                                            .consume())
                                            .code());
                        }
                    }
                }
                // No native provider is configured: a native realm is refused, not silently re-dispatched.
                try (var client =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.basic("external_reader", token, "native"))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
            }
            // Two external providers and no native one: a realm-less Basic token is ambiguous and refused with
            // the realm it needs; selecting either provider admits it.
            try (var server = secondProvider(externalOnly(provider), provider, "/db-service=reader")
                    .withConfig(DozerDbSettings.authentication_providers, List.of("oidc-fixture", "oidc-second"))
                    .withConfig(DozerDbSettings.authorization_providers, List.of("oidc-fixture", "oidc-second"))
                    .build()) {
                String token = provider.token("external_reader", List.of("/db-service"));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("external_reader", token))) {
                    var refused = assertThrows(Neo4jException.class, client::verifyConnectivity);
                    assertEquals(UNAUTHORIZED, refused.code());
                    assertTrue(refused.getMessage().contains("oidc-<provider>"), refused.getMessage());
                }
                for (var realm : List.of("oidc-fixture", "oidc-second"))
                    try (var client =
                            GraphDatabase.driver(server.boltURI(), AuthTokens.basic("external_reader", token, realm))) {
                        client.verifyConnectivity();
                    }
            }
        }
    }

    @Test
    void groupsClaimMayBeOneStringAndMalformedMissingOrOversizedIdentityClaimsAreRefused(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            try (var admin = admin(server)) {
                seed(admin);
            }
            // The documented single-group form selects the mapped role exactly like a one-element list.
            var single =
                    token(provider, Map.of("sub", "subject-a", "preferred_username", "alice", "groups", "/db-service"));
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(single))) {
                assertMappedReaderOnly(client, "single group string");
            }
            var refused = new java.util.LinkedHashMap<String, Map<String, Object>>();
            var valid = Map.<String, Object>of(
                    "sub", "subject-a", "preferred_username", "alice", "groups", List.of("/db-service"));
            refused.put("username number", with(valid, "preferred_username", 42));
            refused.put("username list", with(valid, "preferred_username", List.of("alice")));
            refused.put("username object", with(valid, "preferred_username", Map.of("name", "alice")));
            refused.put("username empty", with(valid, "preferred_username", ""));
            refused.put("username oversized", with(valid, "preferred_username", "a".repeat(257)));
            refused.put("username control character", with(valid, "preferred_username", "ali\u0007ce"));
            refused.put("username missing", with(valid, "preferred_username", null));
            refused.put("subject number", with(valid, "sub", 7));
            refused.put("subject oversized", with(valid, "sub", "s".repeat(257)));
            refused.put("subject missing", with(valid, "sub", null));
            refused.put("groups number", with(valid, "groups", 7));
            refused.put("groups object", with(valid, "groups", Map.of("/db-service", true)));
            refused.put("groups entry number", with(valid, "groups", List.of("/db-service", 7)));
            refused.put("groups entry oversized", with(valid, "groups", List.of("/db-service", "g".repeat(257))));
            refused.put("groups empty string", with(valid, "groups", ""));
            refused.put(
                    "groups oversized list",
                    with(
                            valid,
                            "groups",
                            java.util.stream.IntStream.range(0, 129)
                                    .mapToObj(i -> "/g" + i)
                                    .toList()));
            refused.put("groups missing", with(valid, "groups", null));
            for (var entry : refused.entrySet()) {
                try (var client =
                        GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token(provider, entry.getValue())))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity, entry.getKey())
                                    .code(),
                            entry.getKey());
                }
            }
        }
    }

    /**
     * NEL and another C1 control, the line and paragraph separators, and every bidirectional control: characters
     * that could split a line, or reorder it, for a reader that honours them.
     */
    private static final int[] LINE_CHANGING = {
        0x80, 0x85, 0x9B, 0x9F, 0x2028, 0x2029, 0x061C, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066,
        0x2067, 0x2068, 0x2069
    };

    private static String named(int code) {
        return "U+" + Integer.toHexString(code).toUpperCase(java.util.Locale.ROOT);
    }

    private static OidcTokenValidator validator(Provider provider, boolean hardened) throws Exception {
        var settings = new OidcSettings("fixture");
        var config = org.neo4j.configuration.Config.newBuilder()
                .set(DozerDbSettings.security_hardened, hardened)
                .set(settings.issuer, provider.issuer())
                .set(settings.audience, List.of("dozerdb"))
                .set(settings.jwks_uri, provider.issuer() + "/jwks")
                .set(settings.ca_bundle, provider.ca)
                .set(settings.username_claim, "preferred_username")
                .set(settings.groups_claim, "groups")
                .set(settings.group_to_role_mapping, "/db-service=reader")
                .build();
        return new OidcTokenValidator(config, settings, true);
    }

    /**
     * Names in right-to-left scripts may carry direction marks, and Neo4j refuses none of these characters, so the
     * default profile admits a token whose user name, subject or group holds one and keeps the name as it is. The
     * hardened profile refuses such a token. Both refuse the C0 controls, and both admit the zero-width joiners,
     * which are ordinary spelling in several scripts.
     */
    @Test
    void identityClaimsWithLineSeparatorsOrDirectionControlsAreAdmittedByDefaultAndRefusedWhenHardened(
            @TempDir Path home) throws Exception {
        var valid = Map.<String, Object>of(
                "sub", "subject-a", "preferred_username", "alice", "groups", List.of("/db-service"));
        try (var provider = new Provider(home);
                var standard = validator(provider, false);
                var hardened = validator(provider, true)) {
            for (int code : LINE_CHANGING) {
                String hostile = "ali" + (char) code + "ce";
                var claims = new java.util.LinkedHashMap<String, Map<String, Object>>();
                claims.put("username " + named(code), with(valid, "preferred_username", hostile));
                claims.put("subject " + named(code), with(valid, "sub", hostile));
                claims.put("group " + named(code), with(valid, "groups", List.of("/db-service", hostile)));
                for (var entry : claims.entrySet()) {
                    String token = token(provider, entry.getValue());
                    var admitted = standard.verify(token);
                    assertEquals(
                            entry.getValue().get("preferred_username"),
                            admitted.identity().username(),
                            entry.getKey());
                    // A group with such a character maps to nothing; the mapped group still gives its role.
                    assertEquals(java.util.Set.of("reader"), admitted.roles(), entry.getKey());
                    assertThrows(OidcTokenValidator.Rejected.class, () -> hardened.verify(token), entry.getKey());
                }
            }
            for (int code : new int[] {0x07, 0x0A, 0x0D, 0x7F}) {
                String token = token(provider, with(valid, "preferred_username", "ali" + (char) code + "ce"));
                assertThrows(OidcTokenValidator.Rejected.class, () -> standard.verify(token), named(code));
                assertThrows(OidcTokenValidator.Rejected.class, () -> hardened.verify(token), named(code));
            }
            for (int code : new int[] {0x200C, 0x200D}) {
                String joined = "ali" + (char) code + "ce";
                String token = token(provider, with(valid, "preferred_username", joined));
                assertEquals(joined, standard.verify(token).identity().username(), named(code));
                assertEquals(joined, hardened.verify(token).identity().username(), named(code));
            }
        }
    }

    /**
     * An admitted name with such a character keeps its value as data ({@code SHOW CURRENT USER} returns it as the
     * provider gave it), and every log an operator reads shows the character escaped as {@code \}{@code uXXXX}: the
     * administration-command line in Neo4j's own form, the committed policy change, the login and the denial. No
     * line of {@code security.log}, of its structured layout or of the debug log holds the character itself.
     */
    @Test
    void anAdmittedNameWithLineSeparatorsOrDirectionControlsIsEscapedInEveryLogAnOperatorReads(
            @TempDir Path home, @TempDir Path logs) throws Exception {
        var log = SecurityLogFile.in(logs);
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping,
                                "/db-service=reader;/db-admins=admin")
                        .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                        .build()) {
            try (var admin = admin(server)) {
                seed(admin);
            }
            for (int code : LINE_CHANGING) {
                String hostile = "ali" + (char) code + "ce";
                String role = "escaped_" + Integer.toHexString(code);
                // An administrator runs an administration command that commits a policy change.
                var administrator = Map.<String, Object>of(
                        "sub", "admin-" + code, "preferred_username", hostile, "groups", List.of("/db-admins"));
                try (var client = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.bearer(token(provider, administrator)));
                        var system = client.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            "oidc-fixture:" + hostile,
                            system.run("SHOW CURRENT USER YIELD user")
                                    .single()
                                    .get("user")
                                    .asString(),
                            named(code));
                    system.run("CREATE ROLE " + role).consume();
                    system.run("DROP ROLE " + role).consume();
                }
                // A reader, with one more group that holds the character, is denied a write and a command.
                var reader = Map.<String, Object>of(
                        "sub",
                        "reader-" + code,
                        "preferred_username",
                        hostile,
                        "groups",
                        List.of("/db-service", "gro" + (char) code + "up"));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token(provider, reader)))) {
                    assertMappedReaderOnly(client, named(code));
                }
            }
        }
        String text = log.text();
        String structured = java.nio.file.Files.readString(logs.resolve("security.json"));
        String debug = log.debug();
        for (int code : LINE_CHANGING) {
            for (var written : Map.of("security.log", text, "security.json", structured, "debug.log", debug)
                    .entrySet())
                assertEquals(-1, written.getValue().indexOf(code), written.getKey() + " holds " + named(code));
            String escaped = String.format("ali\\u%04xce", code);
            String role = "escaped_" + Integer.toHexString(code);
            assertTrue(
                    log.lines().stream().anyMatch(line -> line.contains(escaped + "]: CREATE ROLE " + role)),
                    "the command line of " + named(code) + " names " + escaped + ":\n" + text);
            assertTrue(
                    log.lines().stream()
                            .anyMatch(line -> line.contains(escaped) && line.contains("action=AUTHENTICATION_SUCCESS")),
                    "the login of " + named(code) + " names " + escaped);
        }
    }

    @Test
    void equalSubjectsAndUsernamesFromDifferentProvidersStaySeparateIdentitiesWithTheirOwnAuthority(@TempDir Path home)
            throws Exception {
        try (var first = new Provider(java.nio.file.Files.createDirectories(home.resolve("first")));
                var second = new Provider(java.nio.file.Files.createDirectories(home.resolve("second")))) {
            try (var server = secondProvider(
                            OidcAdmissionIntegrationTest.configured(first), second, "/db-service=editor")
                    .withConfig(
                            DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture", "oidc-second"))
                    .withConfig(
                            DozerDbSettings.authorization_providers, List.of("native", "oidc-fixture", "oidc-second"))
                    .build()) {
                try (var admin = admin(server)) {
                    seed(admin);
                }
                var claims = Map.<String, Object>of(
                        "sub", "shared-subject", "preferred_username", "neo4j", "groups", List.of("/db-service"));
                String fromFirst = token(first, claims);
                String fromSecond = token(second, claims);
                try (var reader = GraphDatabase.driver(server.boltURI(), bearer(fromFirst, "oidc-fixture"))) {
                    assertMappedReaderOnly(reader, "first provider");
                }
                try (var editor = GraphDatabase.driver(server.boltURI(), bearer(fromSecond, "oidc-second"));
                        var graph = editor.session(SessionConfig.forDatabase("neo4j"));
                        var system = editor.session(SessionConfig.forDatabase("system"))) {
                    graph.run("MATCH (n:OidcProbe) SET n.value = 42").consume();
                    assertEquals(
                            FORBIDDEN,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> system.run("CREATE ROLE oidc_escalated")
                                                    .consume())
                                    .code());
                }
                // A token is only ever checked against the provider its realm names: neither provider's
                // signature, issuer or keys stand in for the other's.
                for (var crossed : List.of(bearer(fromFirst, "oidc-second"), bearer(fromSecond, "oidc-fixture")))
                    try (var client = GraphDatabase.driver(server.boltURI(), crossed)) {
                        assertEquals(
                                UNAUTHORIZED,
                                assertThrows(Neo4jException.class, client::verifyConnectivity)
                                        .code());
                    }
                // The first provider's reader still cannot write after the second provider's editor did.
                try (var reader = GraphDatabase.driver(server.boltURI(), bearer(fromFirst, "oidc-fixture"))) {
                    assertMappedReaderOnly(reader, "first provider after second");
                }
            }
        }
    }

    @Test
    void trustedUserInfoSuppliesTheSelectedClaimsOnlyAfterVerificationAndForTheSameSubject(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home)) {
            var userInfo = new UserInfo(provider);
            var settings = new OidcSettings("fixture");
            try (var server = OidcAdmissionIntegrationTest.configured(provider)
                    .withConfig(settings.group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                    .withConfig(settings.user_info_uri, provider.issuer() + "/userinfo")
                    .withConfig(settings.get_username_from_user_info, true)
                    .withConfig(settings.get_groups_from_user_info, true)
                    .build()) {
                try (var admin = admin(server)) {
                    seed(admin);
                }
                // The token claims an administrator group and another name; UserInfo, fetched with the
                // verified token, supplies both selected claims for the same subject.
                var token = token(
                        provider,
                        Map.of(
                                "sub",
                                "info-subject",
                                "preferred_username",
                                "token-name",
                                "groups",
                                List.of("/db-admin")));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertMappedReaderOnly(client, "userinfo groups");
                    try (var system = client.session(SessionConfig.forDatabase("system"))) {
                        assertEquals(
                                "oidc-fixture:info-name",
                                system.run("SHOW CURRENT USER YIELD user")
                                        .single()
                                        .get("user")
                                        .asString());
                    }
                }
                assertTrue(userInfo.presented.contains(token), "UserInfo is called with the verified access token");
                // A credential that fails verification never reaches UserInfo.
                int before = userInfo.requests.get();
                String altered = Provider.alteredSignature(token);
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(altered))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                assertEquals(before, userInfo.requests.get());
                var outcomes = new java.util.LinkedHashMap<String, String>();
                outcomes.put("mismatch", UNAUTHORIZED);
                outcomes.put("refused", UNAUTHORIZED);
                outcomes.put("missing-username", UNAUTHORIZED);
                outcomes.put("bad-groups", UNAUTHORIZED);
                outcomes.put("malformed", PROVIDER_FAILED);
                outcomes.put("duplicate", PROVIDER_FAILED);
                outcomes.put("oversized", PROVIDER_FAILED);
                outcomes.put("signed", PROVIDER_FAILED);
                outcomes.put("unavailable", PROVIDER_FAILED);
                for (var outcome : outcomes.entrySet()) {
                    var probe = token(
                            provider,
                            Map.of(
                                    "sub",
                                    outcome.getKey(),
                                    "preferred_username",
                                    "token-name",
                                    "groups",
                                    List.of("/db-service")));
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(probe))) {
                        var refused = assertThrows(Neo4jException.class, client::verifyConnectivity, outcome.getKey());
                        assertEquals(outcome.getValue(), refused.code(), outcome.getKey());
                        assertFalse(String.valueOf(refused.getMessage()).contains("userinfo"), refused.getMessage());
                    }
                }
            }
            // Each claim is selected independently: groups from UserInfo, the username from the token.
            try (var server = OidcAdmissionIntegrationTest.configured(provider)
                    .withConfig(settings.group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                    .withConfig(settings.user_info_uri, provider.issuer() + "/userinfo")
                    .withConfig(settings.get_groups_from_user_info, true)
                    .build()) {
                try (var admin = admin(server)) {
                    seed(admin);
                }
                var token = token(
                        provider,
                        Map.of(
                                "sub",
                                "info-subject",
                                "preferred_username",
                                "token-name",
                                "groups",
                                List.of("/db-admin")));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertMappedReaderOnly(client, "userinfo groups only");
                    try (var system = client.session(SessionConfig.forDatabase("system"))) {
                        assertEquals(
                                "oidc-fixture:token-name",
                                system.run("SHOW CURRENT USER YIELD user")
                                        .single()
                                        .get("user")
                                        .asString());
                    }
                }
            }
            // Discovery may name UserInfo only on its own trusted origin.
            try (var server = OidcAdmissionIntegrationTest.withoutKeySource(provider)
                    .withConfig(settings.well_known_discovery_uri, provider.issuer() + "/discovery-userinfo")
                    .withConfig(settings.group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                    .withConfig(settings.get_groups_from_user_info, true)
                    .build()) {
                try (var admin = admin(server)) {
                    seed(admin);
                }
                var token = token(
                        provider,
                        Map.of(
                                "sub",
                                "info-subject",
                                "preferred_username",
                                "token-name",
                                "groups",
                                List.of("/db-admin")));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertMappedReaderOnly(client, "discovered userinfo");
                }
            }
            try (var server = OidcAdmissionIntegrationTest.withoutKeySource(provider)
                    .withConfig(settings.well_known_discovery_uri, provider.issuer() + "/discovery-foreign-userinfo")
                    .withConfig(settings.get_groups_from_user_info, true)
                    .build()) {
                int alternate = provider.alternateRequests.get();
                var token = token(
                        provider,
                        Map.of(
                                "sub",
                                "info-subject",
                                "preferred_username",
                                "token-name",
                                "groups",
                                List.of("/db-service")));
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertEquals(
                            PROVIDER_FAILED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                assertEquals(alternate, provider.alternateRequests.get());
            }
        }
    }

    /** A controlled UserInfo endpoint; its answer is chosen by the presented token's subject. */
    static final class UserInfo {
        final java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.Set<String> presented = java.util.concurrent.ConcurrentHashMap.newKeySet();

        UserInfo(Provider provider) {
            provider.server.createContext("/userinfo", exchange -> {
                requests.incrementAndGet();
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                String token =
                        authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7) : "";
                presented.add(token);
                String subject;
                try {
                    subject = com.nimbusds.jwt.SignedJWT.parse(token)
                            .getJWTClaimsSet()
                            .getSubject();
                } catch (Exception malformed) {
                    subject = "";
                }
                int status = 200;
                String type = "application/json";
                byte[] body;
                switch (subject) {
                    case "mismatch" ->
                        body = JSON.writeValueAsBytes(Map.of(
                                "sub",
                                "someone-else",
                                "preferred_username",
                                "info-name",
                                "groups",
                                List.of("/db-service")));
                    case "refused" -> {
                        status = 401;
                        body = new byte[0];
                    }
                    case "missing-username" ->
                        body = JSON.writeValueAsBytes(Map.of("sub", subject, "groups", List.of("/db-service")));
                    case "bad-groups" ->
                        body = JSON.writeValueAsBytes(
                                Map.of("sub", subject, "preferred_username", "info-name", "groups", 7));
                    case "malformed" -> body = "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    case "duplicate" ->
                        body = ("{\"sub\":\"duplicate\",\"sub\":\"duplicate\","
                                        + "\"preferred_username\":\"info-name\",\"groups\":[\"/db-service\"]}")
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    case "oversized" ->
                        body = JSON.writeValueAsBytes(Map.of(
                                "sub",
                                subject,
                                "preferred_username",
                                "info-name",
                                "groups",
                                List.of("/db-service"),
                                "padding",
                                "p".repeat(300 * 1024)));
                    case "signed" -> {
                        type = "application/jwt";
                        body = token.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                    }
                    case "unavailable" -> {
                        status = 503;
                        body = new byte[0];
                    }
                    default ->
                        body = JSON.writeValueAsBytes(Map.of(
                                "sub", subject, "preferred_username", "info-name", "groups", List.of("/db-service")));
                }
                exchange.getResponseHeaders().add("Content-Type", type);
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                if (body.length > 0) exchange.getResponseBody().write(body);
                exchange.close();
            });
            for (var entry : Map.of(
                            "/discovery-userinfo", provider.issuer() + "/userinfo",
                            "/discovery-foreign-userinfo",
                                    "https://localhost:"
                                            + provider.alternate.getAddress().getPort() + "/jwks")
                    .entrySet())
                serveJson(
                        provider,
                        entry.getKey(),
                        () -> Map.of(
                                "issuer",
                                provider.issuer(),
                                "jwks_uri",
                                provider.issuer() + "/jwks",
                                "userinfo_endpoint",
                                entry.getValue()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachLoginUsesItsOwnGroupsEvenWithWarmNativeAuthority(boolean linked, @TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(DozerDbSettings.require_local_user, linked)
                        .withConfig(DozerDbSettings.authorization_providers, List.of("native", "oidc-fixture"))
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping, "/writers=editor;/readers=reader")
                        .build();
                var admin = admin(server);
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            seed(admin);
            system.run("CREATE USER alice SET PASSWORD 'alice-native-canary' CHANGE NOT REQUIRED")
                    .consume();
            system.run("GRANT ROLE reader TO alice").consume();
            if (linked) {
                system.run("ALTER USER alice SET AUTH 'oidc-fixture' {SET ID 'neo4j'}")
                        .consume();
            }
            // The claim collides with the active native administrator. Only the explicit link selects alice.
            try (var local = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("alice", "alice-native-canary"))) {
                assertMappedReaderOnly(local, "native before provider login");
                var writer = provider.token("neo4j", List.of("/writers"));
                var reader = provider.token("neo4j", linked ? List.of() : List.of("/readers"));
                try (var first = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(writer));
                        var graph = first.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            linked ? "alice" : "oidc-fixture:neo4j",
                            OidcNameCollisionIntegrationTest.currentUser(first));
                    String write = "MATCH (n:OidcProbe) SET n.step = n.step + 1 RETURN n.step";
                    assertEquals(1, graph.run(write).single().get(0).asInt());
                    try (var second = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(reader))) {
                        assertMappedReaderOnly(second, "same subject without writers group");
                    }
                    assertMappedReaderOnly(local, "native after provider login");
                    var expired = provider.token(
                            "independent-service",
                            "neo4j",
                            List.of("/writers"),
                            provider.key,
                            Instant.now().minusSeconds(5));
                    try (var stale = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(expired))) {
                        assertEquals(
                                "Neo.ClientError.Security.TokenExpired",
                                assertThrows(Neo4jException.class, stale::verifyConnectivity)
                                        .code());
                    }
                    assertEquals(2, graph.run(write).single().get(0).asInt());
                    if (linked) {
                        system.run("ALTER USER alice REMOVE AUTH 'oidc-fixture'")
                                .consume();
                        assertEquals(
                                UNAUTHORIZED,
                                assertThrows(
                                                Neo4jException.class,
                                                () -> graph.run(write).consume())
                                        .code());
                        try (var fresh = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(writer))) {
                            assertEquals(
                                    UNAUTHORIZED,
                                    assertThrows(Neo4jException.class, fresh::verifyConnectivity)
                                            .code());
                        }
                        assertMappedReaderOnly(local, "native after unlink");
                    }
                }
            }
        }
    }

    @Test
    void requiredLocalUserLinksTheExternalIdentityToItsLocalNameStatusHomeAndNativeRoles(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server =
                        localUsers(provider, List.of("native", "oidc-fixture")).build()) {
            String token = provider.token("jake-idp-id", List.of("/db-service"));
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE DATABASE jakehome").consume();
                // An unlinked identity is refused even though its token is valid.
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'} SET HOME DATABASE jakehome")
                        .consume();
                system.run("GRANT ROLE editor TO jake").consume();
                var auth = system.run("SHOW USERS WITH AUTH YIELD user, provider, auth WHERE user = 'jake' "
                                + "RETURN provider, auth")
                        .list(r -> r.get("provider").asString() + " "
                                + r.get("auth").toString());
                assertEquals(1, auth.size(), auth.toString());
                assertTrue(auth.get(0).startsWith("oidc-fixture "), auth.toString());
                assertTrue(auth.get(0).contains("jake-idp-id"), auth.toString());
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    try (var system2 = client.session(SessionConfig.forDatabase("system"))) {
                        assertEquals(
                                "jake",
                                system2.run("SHOW CURRENT USER YIELD user")
                                        .single()
                                        .get("user")
                                        .asString());
                    }
                    // The linked user's home database is the default for a session that names none.
                    try (var defaulted = client.session()) {
                        assertEquals(
                                "jakehome",
                                defaulted.run("RETURN 1").consume().database().name());
                    }
                    // Roles are the union of the linked user's native roles (editor writes) and the mapped
                    // provider group (reader), and nothing more.
                    try (var graph = client.session(SessionConfig.forDatabase("neo4j"));
                            var administration = client.session(SessionConfig.forDatabase("system"))) {
                        graph.run("MATCH (n:OidcProbe) SET n.linked = true").consume();
                        assertEquals(
                                FORBIDDEN,
                                assertThrows(
                                                Neo4jException.class,
                                                () -> administration
                                                        .run("CREATE ROLE oidc_escalated")
                                                        .consume())
                                        .code());
                    }
                }
                // The external-only local user has no password: no native login, with any credential.
                for (var attempt : List.of(
                        AuthTokens.basic("jake", token),
                        AuthTokens.basic("jake", ""),
                        AuthTokens.basic("jake", "jake-idp-id")))
                    try (var client = GraphDatabase.driver(server.boltURI(), attempt)) {
                        assertEquals(
                                UNAUTHORIZED,
                                assertThrows(Neo4jException.class, client::verifyConnectivity)
                                        .code());
                    }
            }
        }
    }

    @Test
    void linksAreProviderQualifiedAndANativeUserOfTheSameNameIsNeverAssociated(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = secondProvider(
                                localUsers(provider, List.of("native", "oidc-fixture", "oidc-second")),
                                provider,
                                "/db-service=reader")
                        .withConfig(
                                DozerDbSettings.authentication_providers,
                                List.of("native", "oidc-fixture", "oidc-second"))
                        .build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                // A powerful native account whose name equals the token's username, without any link.
                system.run("CREATE USER `shared-id` SET PASSWORD 'native-canary-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE admin TO `shared-id`").consume();
                // The same identifier linked under the other provider.
                system.run("CREATE USER other SET AUTH 'oidc-second' {SET ID 'shared-id'}")
                        .consume();
                system.run("GRANT ROLE editor TO other").consume();
                String token = provider.token("shared-id", List.of("/db-service"));
                try (var client = GraphDatabase.driver(server.boltURI(), bearer(token, "oidc-fixture"))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                // Through its own provider the link resolves to its own local user only.
                try (var client = GraphDatabase.driver(server.boltURI(), bearer(token, "oidc-second"));
                        var own = client.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            "other",
                            own.run("SHOW CURRENT USER YIELD user")
                                    .single()
                                    .get("user")
                                    .asString());
                    assertEquals(
                            FORBIDDEN,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> own.run("CREATE ROLE oidc_escalated")
                                                    .consume())
                                    .code());
                }
                // A provider identifier may belong to one local user only.
                var duplicate = assertThrows(
                        Neo4jException.class,
                        () -> system.run("CREATE USER again SET AUTH 'oidc-second' {SET ID 'shared-id'}")
                                .consume());
                assertTrue(duplicate.getMessage().contains("again"), duplicate.getMessage());
                assertEquals(
                        0,
                        system.run("SHOW USERS YIELD user WHERE user = 'again' RETURN user")
                                .list()
                                .size());
            }
        }
    }

    @Test
    void aLinkedIdentityDeniedOnAnOpenConnectionIsRecordedUnderTheLocalNameItActsAs(@TempDir Path home)
            throws Exception {
        var log = home.resolve("events.json");
        try (var provider = new Provider(home);
                var server = localUsers(provider, List.of("native", "oidc-fixture"))
                        .withConfig(
                                org.neo4j.configuration.GraphDatabaseSettings.server_logging_config_path,
                                OidcAdmissionIntegrationTest.securityEventLog(home, log))
                        .build()) {
            String token = provider.token("jake-idp-id", List.of("/db-service"));
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = client.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("MATCH (n:OidcProbe) RETURN n").consume();
                    system.run("ALTER USER jake SET STATUS SUSPENDED").consume();
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> graph.run("MATCH (n:OidcProbe) RETURN n")
                                                    .consume())
                                    .code());
                }
            }
            // The denial names the identity as its admission did: the linked local user, not the provider's
            // username claim.
            for (var action : List.of("AUTHENTICATION_SUCCESS", "AUTHORIZATION_DENIED")) {
                var event = OidcAdmissionIntegrationTest.securityEvent(log, "oidc-fixture", action)
                        .path("dozerdb");
                for (var field : List.of("authenticatedUser", "executingUser"))
                    assertEquals("jake", event.path(field).asText(), action + " " + field);
            }
        }
    }

    @Test
    void suspendingRenamingOrUnlinkingTheLocalUserTakesEffectWithoutReusingStaleAuthority(@TempDir Path home)
            throws Exception {
        var securityLog = SecurityLogFile.in(home.resolve("logs"));
        try (var provider = new Provider(home);
                var server = localUsers(provider, List.of("native", "oidc-fixture"))
                        .withConfig(
                                org.neo4j.configuration.GraphDatabaseSettings.server_logging_config_path,
                                securityLog.configuration())
                        .build()) {
            String token = provider.token("jake-idp-id", List.of("/db-service"));
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                system.run("GRANT ROLE editor TO jake").consume();
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = client.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("MATCH (n:OidcProbe) SET n.step = 1").consume();
                    // Suspension: refuses the open connection's next work and every new login.
                    system.run("ALTER USER jake SET STATUS SUSPENDED").consume();
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> graph.run("MATCH (n:OidcProbe) SET n.step = 2")
                                                    .consume())
                                    .code());
                }
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                system.run("ALTER USER jake SET STATUS ACTIVE").consume();
                // Rename: an established connection must authenticate again; a new login resolves the link
                // to the new name, and a new user taking the old name gains nothing from it.
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = client.session(SessionConfig.forDatabase("neo4j"))) {
                    graph.run("MATCH (n:OidcProbe) SET n.step = 3").consume();
                    system.run("RENAME USER jake TO jacob").consume();
                    system.run("CREATE USER jake SET PASSWORD 'reused-name-canary-123' CHANGE NOT REQUIRED")
                            .consume();
                    system.run("GRANT ROLE admin TO jake").consume();
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> graph.run("MATCH (n:OidcProbe) SET n.step = 4")
                                                    .consume())
                                    .code());
                }
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var own = client.session(SessionConfig.forDatabase("system"));
                        var graph = client.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            "jacob",
                            own.run("SHOW CURRENT USER YIELD user")
                                    .single()
                                    .get("user")
                                    .asString());
                    graph.run("MATCH (n:OidcProbe) SET n.step = 5").consume();
                    assertEquals(
                            FORBIDDEN,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> own.run("CREATE ROLE oidc_escalated")
                                                    .consume())
                                    .code());
                }
                // Unlinking during an open transaction retires it before commit; the token then admits nothing.
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                        var graph = client.session(SessionConfig.forDatabase("neo4j"));
                        var tx = graph.beginTransaction()) {
                    tx.run("MATCH (n:OidcProbe) SET n.step = 6").consume();
                    // A user keeps at least one auth provider, so the link is replaced by a native password.
                    system.run("ALTER USER jacob REMOVE AUTH 'oidc-fixture' SET AUTH 'native' "
                                    + "{SET PASSWORD 'jacob-native-canary-123' SET PASSWORD CHANGE NOT REQUIRED}")
                            .consume();
                    assertThrows(Neo4jException.class, () -> {
                        tx.run("MATCH (n:OidcProbe) SET n.step = 7").consume();
                        tx.commit();
                    });
                }
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                // Changing the linked identifier moves the link: the old identifier is refused, the new admitted.
                system.run("ALTER USER jacob SET AUTH 'oidc-fixture' {SET ID 'jacob-new-id'}")
                        .consume();
                // A pure link change is itself a recorded policy change attributed to the linked user.
                var change = securityLog.policyEvents().getLast();
                String action = String.valueOf(change.get("action"));
                assertTrue(List.of(action.split(",")).contains("EXTERNAL_AUTH_CHANGE"), action);
                assertEquals(1, ((List<?>) change.get("targets")).size());
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertEquals(
                            UNAUTHORIZED,
                            assertThrows(Neo4jException.class, client::verifyConnectivity)
                                    .code());
                }
                try (var client = GraphDatabase.driver(
                                server.boltURI(), AuthTokens.bearer(provider.token("jacob-new-id", List.of())));
                        var own = client.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            "jacob",
                            own.run("SHOW CURRENT USER YIELD user")
                                    .single()
                                    .get("user")
                                    .asString());
                }
                try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                    assertEquals(
                            5,
                            graph.run("MATCH (n:OidcProbe) RETURN n.step AS step")
                                    .single()
                                    .get("step")
                                    .asInt());
                }
            }
        }
    }

    @Test
    void nativeOnlyAuthorizationTakesRolesFromTheLinkedUserAndIgnoresProviderGroups(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = localUsers(provider, List.of("native"))
                        .withConfig(
                                new OidcSettings("fixture").group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                        .build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                system.run("GRANT ROLE reader TO jake").consume();
            }
            // The token's administrator group is not a role source on this server.
            try (var client = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.bearer(provider.token("jake-idp-id", List.of("/db-admin"))))) {
                assertMappedReaderOnly(client, "native authorization only");
            }
        }
    }

    /**
     * A linked local user without a home database of its own has the default database as its home, also when the
     * default database's name is configured in mixed case: the access {@code PUBLIC} grants on the home database and
     * a grant on the home graph apply there, and nowhere else.
     */
    @Test
    void aLinkedUserWithoutAHomeOfItsOwnIsAtHomeInAMixedCaseDefaultDatabase(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = localUsers(provider, List.of("native"))
                        .withConfig(GraphDatabaseSettings.initial_default_database, "Movies")
                        .build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                try (var graph = admin.session(SessionConfig.forDatabase("movies"))) {
                    graph.run("CREATE (:OidcProbe {value: 42})").consume();
                }
                system.run("CREATE DATABASE other").consume();
                try (var graph = admin.session(SessionConfig.forDatabase("other"))) {
                    graph.run("CREATE (:OidcProbe {value: 7})").consume();
                }
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                system.run("CREATE ROLE homereader").consume();
                system.run("GRANT MATCH {*} ON HOME GRAPH NODES * TO homereader")
                        .consume();
                system.run("GRANT ROLE homereader TO jake").consume();
            }
            try (var client = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.bearer(provider.token("jake-idp-id", List.of("/db-service"))))) {
                try (var defaulted = client.session()) {
                    var result = defaulted.run("MATCH (n:OidcProbe) RETURN n.value AS value");
                    assertEquals(42, result.single().get("value").asInt(), "the home grant does not apply");
                    assertEquals(
                            "movies",
                            result.consume().database().name(),
                            "a session that names no database is not given the default database");
                }
                try (var named = client.session(SessionConfig.forDatabase("Movies"))) {
                    assertEquals(
                            42,
                            named.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                    .single()
                                    .get("value")
                                    .asInt());
                }
                try (var other = client.session(SessionConfig.forDatabase("other"))) {
                    assertEquals(
                            FORBIDDEN,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> other.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                                                    .consume(),
                                            "a database that is not the user's home was served")
                                    .code());
                }
            }
        }
    }

    @Test
    void withoutRequiredLocalUsersLinksHaveNoEffectAndExternalLinksAreAcceptedWithNotifications(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider).build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                var created = system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                assertTrue(
                        created.notifications().stream().anyMatch(n -> n.code().contains("ExternalAuthNotEnabled")),
                        created.notifications().toString());
                system.run("GRANT ROLE editor TO jake").consume();
                var undefined = system.run("ALTER USER jake SET AUTH 'oidc-elsewhere' {SET ID 'x'}")
                        .consume();
                assertTrue(
                        undefined.notifications().stream()
                                .anyMatch(n -> n.code().contains("AuthProviderNotDefined")),
                        undefined.notifications().toString());
            }
            // The link has no bearing: the identity keeps its own provider-qualified name and only its mapped
            // group's role.
            try (var client = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.bearer(provider.token("jake-idp-id", List.of("/db-service"))))) {
                assertMappedReaderOnly(client, "links without required local users");
                try (var own = client.session(SessionConfig.forDatabase("system"))) {
                    assertEquals(
                            "oidc-fixture:jake-idp-id",
                            own.run("SHOW CURRENT USER YIELD user")
                                    .single()
                                    .get("user")
                                    .asString());
                }
            }
        }
    }

    @Test
    void aDiscoveredUserInfoEndpointMustBeBoundedFromTheIssuerAndIsOtherwiseAProviderOutage(@TempDir Path home)
            throws Exception {
        try (var provider = new Provider(home)) {
            new UserInfo(provider);
            for (var entry : Map.of(
                            // Same origin and reachable (the UserInfo context serves every path below it), but
                            // longer than any endpoint the provider documents may name.
                            "/discovery-userinfo-long",
                            Map.<String, Object>of(
                                    "issuer",
                                    provider.issuer(),
                                    "userinfo_endpoint",
                                    provider.issuer() + "/userinfo/" + "x".repeat(2100)),
                            "/discovery-userinfo-other-issuer",
                            Map.<String, Object>of(
                                    "issuer",
                                    provider.issuer() + "/other",
                                    "userinfo_endpoint",
                                    provider.issuer() + "/userinfo"),
                            "/discovery-userinfo-number-issuer",
                            Map.<String, Object>of("issuer", 7, "userinfo_endpoint", provider.issuer() + "/userinfo"))
                    .entrySet()) serveJson(provider, entry.getKey(), entry::getValue);
            var settings = new OidcSettings("fixture");
            var token = token(
                    provider,
                    Map.of("sub", "info-subject", "preferred_username", "token-name", "groups", List.of("/db-admin")));
            // A provider document the server cannot use is an outage, never a verdict on the credential.
            for (var document : List.of(
                    "/discovery-userinfo-long",
                    "/discovery-userinfo-other-issuer",
                    "/discovery-userinfo-number-issuer")) {
                try (var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(settings.well_known_discovery_uri, provider.issuer() + document)
                        .withConfig(settings.get_groups_from_user_info, true)
                        .build()) {
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                        assertEquals(
                                PROVIDER_FAILED,
                                assertThrows(Neo4jException.class, client::verifyConnectivity, document)
                                        .code(),
                                document);
                    }
                }
            }
        }
    }

    @Test
    void aFailedUserInfoDiscoveryIsNotRepeatedByEveryLoginWithinTheKeyRetryBound(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home)) {
            new UserInfo(provider);
            var discoveryRequests = new java.util.concurrent.atomic.AtomicInteger();
            var discoveryDown = new java.util.concurrent.atomic.AtomicBoolean(true);
            serveJson(provider, "/discovery-userinfo-flaky", () -> {
                discoveryRequests.incrementAndGet();
                return discoveryDown.get()
                        ? null
                        : Map.of("issuer", provider.issuer(), "userinfo_endpoint", provider.issuer() + "/userinfo");
            });
            var settings = new OidcSettings("fixture");
            var token = token(
                    provider,
                    Map.of("sub", "info-subject", "preferred_username", "token-name", "groups", List.of("/db-admin")));
            // Logins fail fast as an outage within the key endpoint's retry bound, then discovery is tried again.
            try (var server = OidcAdmissionIntegrationTest.configured(provider)
                    .withConfig(settings.group_to_role_mapping, "/db-service=reader;/db-admin=admin")
                    .withConfig(settings.well_known_discovery_uri, provider.issuer() + "/discovery-userinfo-flaky")
                    .withConfig(settings.get_groups_from_user_info, true)
                    .build()) {
                try (var admin = admin(server)) {
                    seed(admin);
                }
                for (int attempt = 0; attempt < 3; attempt++)
                    try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                        assertEquals(
                                PROVIDER_FAILED,
                                assertThrows(Neo4jException.class, client::verifyConnectivity)
                                        .code());
                    }
                assertEquals(1, discoveryRequests.get());
                discoveryDown.set(false);
                Thread.sleep(java.time.Duration.ofSeconds(11).toMillis());
                try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                    assertMappedReaderOnly(client, "discovery recovered");
                }
                assertEquals(2, discoveryRequests.get());
            }
        }
    }

    @Test
    void anAmbiguousUserAuthProviderLinkLinksNoUserAndIsRefusedAsUnauthorized(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server =
                        localUsers(provider, List.of("native", "oidc-fixture")).build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'shared-id'}")
                        .consume();
                system.run("CREATE USER jill SET PASSWORD 'jill-password-123' CHANGE NOT REQUIRED")
                        .consume();
                // The same provider and ID for a second user: refused by the link's uniqueness.
                var duplicate = assertThrows(
                        Neo4jException.class,
                        () -> system.run("ALTER USER jill SET AUTH 'oidc-fixture' {SET ID 'shared-id'}")
                                .consume());
                assertTrue(duplicate.code().startsWith("Neo.ClientError."), duplicate.code());
            }
            // Approved real-persistence seam: administration commands refuse a shared link, so a direct store
            // write creates one (as an inconsistent or foreign store could hold it).
            try (var tx = server.databaseManagementService().database("system").beginTx()) {
                var auth = tx.findNode(org.neo4j.graphdb.Label.label("Auth"), "id", "shared-id");
                tx.findNode(org.neo4j.graphdb.Label.label("User"), "name", "jill")
                        .createRelationshipTo(auth, org.neo4j.graphdb.RelationshipType.withName("HAS_AUTH"));
                tx.commit();
            }
            // Neither user is chosen: the identity is not linked, which is a refused login, not a provider outage
            // that invites retries.
            try (var client = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.bearer(provider.token("shared-id", List.of("/db-service"))))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
        }
    }

    @Test
    void changingUserAuthProviderLinksRequiresTheSetAuthPrivilege(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server =
                        localUsers(provider, List.of("native", "oidc-fixture")).build()) {
            try (var admin = admin(server);
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                seed(admin);
                system.run("CREATE USER jake SET AUTH 'oidc-fixture' {SET ID 'jake-idp-id'}")
                        .consume();
                system.run("CREATE USER target SET PASSWORD 'target-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("GRANT ROLE admin TO target").consume();
                system.run("CREATE USER manager SET PASSWORD 'manager-password-123' CHANGE NOT REQUIRED")
                        .consume();
                system.run("CREATE ROLE user_manager").consume();
                // Every part of ALTER USER except SET AUTH.
                system.run("GRANT SET PASSWORDS ON DBMS TO user_manager").consume();
                system.run("GRANT SET USER STATUS ON DBMS TO user_manager").consume();
                system.run("GRANT SET USER HOME DATABASE ON DBMS TO user_manager")
                        .consume();
                system.run("GRANT SHOW USER ON DBMS TO user_manager").consume();
                system.run("GRANT ROLE user_manager TO manager").consume();
            }
            var links = "SHOW USERS WITH AUTH YIELD user, provider, auth WHERE provider <> 'native' "
                    + "RETURN user, provider, auth.id AS id ORDER BY user";
            List<String> before;
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                before = system.run(links).list(r -> r.values().toString());
            }
            try (var manager = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("manager", "manager-password-123"));
                    var system = manager.session(SessionConfig.forDatabase("system"))) {
                // Linking an external identity to an administrator, or rewriting or removing an existing link,
                // is refused without SET AUTH; the other granted parts still work.
                for (var command : List.of(
                        "ALTER USER target SET AUTH 'oidc-fixture' {SET ID 'attacker-id'}",
                        "ALTER USER jake SET AUTH 'oidc-fixture' {SET ID 'attacker-id'}",
                        "ALTER USER jake REMOVE AUTH 'oidc-fixture' SET PASSWORD 'jake-password-123' "
                                + "CHANGE NOT REQUIRED"))
                    assertEquals(
                            FORBIDDEN,
                            assertThrows(
                                            Neo4jException.class,
                                            () -> system.run(command).consume(),
                                            command)
                                    .code(),
                            command);
                system.run("ALTER USER target SET STATUS SUSPENDED").consume();
                system.run("ALTER USER target SET STATUS ACTIVE").consume();
            }
            try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                assertEquals(before, system.run(links).list(r -> r.values().toString()));
                system.run("GRANT SET AUTH ON DBMS TO user_manager").consume();
            }
            // The external identity is still not linked to the administrator.
            try (var client = GraphDatabase.driver(
                    server.boltURI(), AuthTokens.bearer(provider.token("attacker-id", List.of("/db-service"))))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, client::verifyConnectivity)
                                .code());
            }
            // With the privilege the same command is accepted (control).
            try (var manager = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("manager", "manager-password-123"));
                    var system = manager.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER USER target SET AUTH 'oidc-fixture' {SET ID 'target-idp-id'}")
                        .consume();
            }
        }
    }

    @Test
    void anExternalLinkStoredByAnotherEditionLinksNoIdentityUntilAnAdministratorSetsItAgain(@TempDir Path home)
            throws Exception {
        Path data = home.resolve("data");
        // An existing installation without enforced roles: alice has a native password.
        try (var legacy = org.neo4j.harness.DozerDbBuilders.newInProcessBuilder()
                        .withDisabledServer()
                        .withConfig(org.neo4j.configuration.GraphDatabaseSettings.data_directory, data)
                        .build();
                var client = GraphDatabase.driver(legacy.boltURI(), AuthTokens.none());
                var system = client.session(SessionConfig.forDatabase("system"))) {
            system.run("CREATE USER alice SET PASSWORD 'alice-legacy-password-1' CHANGE NOT REQUIRED")
                    .consume();
            // Persisted-state supplement: alice's external link as another edition stores it.
            try (var tx = legacy.databaseManagementService().database("system").beginTx()) {
                var link = tx.createNode(org.neo4j.dbms.systemgraph.SecurityGraphDbmsModel.AUTH_LABEL);
                link.setProperty("provider", "oidc-fixture");
                link.setProperty("id", "alice-idp-id");
                tx.findNode(org.neo4j.graphdb.Label.label("User"), "name", "alice")
                        .createRelationshipTo(link, org.neo4j.dbms.systemgraph.SecurityGraphDbmsModel.HAS_AUTH_TYPE);
                tx.commit();
            }
        }
        try (var provider = new Provider(home);
                var server = localUsers(provider, List.of("native", "oidc-fixture"))
                        .withConfig(org.neo4j.configuration.GraphDatabaseSettings.data_directory, data)
                        .build()) {
            String token = provider.token("alice-idp-id", List.of("/db-service"));
            // The upgrade kept alice's native access as an administrator; the stored link is ignored, so the external
            // identity is not alice and, with required local users, is not admitted.
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                assertEquals(
                        UNAUTHORIZED,
                        assertThrows(Neo4jException.class, external::verifyConnectivity)
                                .code());
            }
            try (var alice = GraphDatabase.driver(
                            server.boltURI(), AuthTokens.basic("alice", "alice-legacy-password-1"));
                    var system = alice.session(SessionConfig.forDatabase("system"))) {
                system.run("ALTER USER alice REMOVE AUTH 'oidc-fixture'").consume();
                system.run("ALTER USER alice SET AUTH 'oidc-fixture' {SET ID 'alice-idp-id'}")
                        .consume();
            }
            // Set by an administrator here, the link is DozerDB's own and links the identity to alice.
            try (var external = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token));
                    var system = external.session(SessionConfig.forDatabase("system"))) {
                assertEquals(
                        "alice",
                        system.run("SHOW CURRENT USER YIELD user")
                                .single()
                                .get("user")
                                .asString());
            }
        }
    }

    static Neo4jBuilder localUsers(Provider provider, List<String> authorization) {
        return OidcAdmissionIntegrationTest.configured(provider)
                .withConfig(DozerDbSettings.require_local_user, true)
                .withConfig(DozerDbSettings.authorization_providers, authorization);
    }

    /** Serves the supplied document as JSON at {@code path}; a null document answers 500 with no body. */
    static void serveJson(Provider provider, String path, java.util.function.Supplier<Object> document) {
        provider.server.createContext(path, exchange -> {
            Object value = document.get();
            if (value == null) exchange.sendResponseHeaders(500, -1);
            else {
                byte[] body = JSON.writeValueAsBytes(value);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
    }

    /** A second provider {@code oidc-second} trusting {@code provider}; callers choose the provider chains. */
    static Neo4jBuilder secondProvider(Neo4jBuilder builder, Provider provider, String groupToRoleMapping) {
        var second = new OidcSettings("second");
        return builder.withConfig(second.issuer, provider.issuer())
                .withConfig(second.audience, List.of("dozerdb"))
                .withConfig(second.jwks_uri, provider.issuer() + "/jwks")
                .withConfig(second.ca_bundle, provider.ca)
                .withConfig(second.username_claim, "preferred_username")
                .withConfig(second.group_to_role_mapping, groupToRoleMapping);
    }

    @Test
    void standaloneClientIdHasNoAuthorizationEffectAndIsReportedAsUnused(@TempDir Path home) throws Exception {
        try (var provider = new Provider(home);
                var server = OidcAdmissionIntegrationTest.configured(provider)
                        .withConfig(new OidcSettings("fixture").client_id, "dozer-browser")
                        .build()) {
            try (var admin = admin(server)) {
                seed(admin);
            }
            // No authorized-party check is invented from the unused setting.
            var token = token(
                    provider,
                    Map.of(
                            "sub",
                            "service",
                            "preferred_username",
                            "svc",
                            "azp",
                            "another-client",
                            "groups",
                            List.of("/db-service")));
            try (var client = GraphDatabase.driver(server.boltURI(), AuthTokens.bearer(token))) {
                assertMappedReaderOnly(client, "client_id unused");
            }
            var debug = server.config()
                    .get(org.neo4j.configuration.GraphDatabaseSettings.logs_directory)
                    .resolve("debug.log");
            String log = java.nio.file.Files.readString(debug);
            assertTrue(log.contains("dbms.security.oidc.fixture.client_id has no effect"), "warning in " + debug);
        }
    }

    // ------------------------------------------------------------------------------------------------------------

    static Map<String, Object> with(Map<String, Object> base, String key, Object value) {
        var changed = new HashMap<>(base);
        changed.put(key, value);
        return changed;
    }

    static Neo4jBuilder externalOnly(Provider provider) {
        return OidcAdmissionIntegrationTest.configured(provider)
                .withConfig(DozerDbSettings.authentication_providers, List.of("oidc-fixture"))
                .withConfig(DozerDbSettings.authorization_providers, List.of("oidc-fixture"));
    }

    static Driver admin(Neo4j server) {
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO '" + ADMIN_PASSWORD + "'")
                    .consume();
        }
        return GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
    }

    static void seed(Driver admin) {
        try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
            // Every property name the tests write exists, so editors need no token-creation right.
            graph.run("CREATE (:OidcProbe {value: 42, step: 0, linked: false})").consume();
        }
    }

    /** Reads the seeded value; writing and administration are refused and change nothing. */
    static void assertMappedReaderOnly(Driver client, String context) {
        try (var read = client.session(SessionConfig.forDatabase("neo4j"));
                var system = client.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    42,
                    read.run("MATCH (n:OidcProbe) RETURN n.value AS value")
                            .single()
                            .get("value")
                            .asInt(),
                    context);
            assertEquals(
                    FORBIDDEN,
                    assertThrows(
                                    Neo4jException.class,
                                    () -> read.run("MATCH (n:OidcProbe) SET n.value = 99")
                                            .consume(),
                                    context)
                            .code(),
                    context);
            assertEquals(
                    FORBIDDEN,
                    assertThrows(
                                    Neo4jException.class,
                                    () -> system.run("CREATE ROLE oidc_escalated")
                                            .consume(),
                                    context)
                            .code(),
                    context);
        }
    }

    /** An at+jwt access token from {@code provider} with exactly these claims besides the time and audience. */
    static String token(Provider provider, Map<String, Object> claims) throws Exception {
        var now = Instant.now().getEpochSecond();
        var all = new HashMap<String, Object>();
        all.put("iss", provider.issuer());
        all.put("aud", "dozerdb");
        all.put("iat", now);
        all.put("exp", now + 120);
        all.putAll(claims);
        all.values().removeIf(java.util.Objects::isNull);
        return provider.raw(all, JWSAlgorithm.RS256, "at+jwt", provider.key.getKeyID());
    }

    static AuthToken bearer(String token, String realm) {
        return AuthTokens.custom("", token, realm, "bearer", Map.of());
    }
}
