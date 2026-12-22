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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.harness.DozerDbBuilders;

class OidcConfigurationIntegrationTest {
    @Test
    void emptyAuthorizationChainRefusesStartupWithActionableDiagnostic() {
        assertThatThrownBy(() -> {
                    try (var ignored = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.authorization_providers, List.of())
                            .build()) {}
                })
                .hasStackTraceContaining("dbms.security.authorization_providers")
                .hasStackTraceContaining("nonempty");
    }

    @Test
    void nativeAuthenticationWithoutNativeAuthorizationRefusesStartup() {
        var external = new OidcSettings("fixture");
        assertThatThrownBy(() -> {
                    try (var ignored = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture"))
                            .withConfig(DozerDbSettings.authorization_providers, List.of("oidc-fixture"))
                            .withConfig(external.issuer, "https://identity.example/realm")
                            .withConfig(external.audience, List.of("dozerdb"))
                            .withConfig(external.jwks_uri, "https://identity.example/jwks")
                            .build()) {}
                })
                .hasStackTraceContaining("dbms.security.authorization_providers")
                .hasStackTraceContaining("native authentication requires native authorization");
    }

    @Test
    void aProviderNameContainingAColonIsRefusedSoTheFirstColonOfAQualifiedNameEndsTheProviderName() {
        // A ':' in a provider name would let oidc-a + "b:c" and oidc-a:b + "c" share the name oidc-a:b:c.
        assertThatThrownBy(() -> Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.a:b.issuer", "https://identity.example/realm"))
                        .build())
                .hasStackTraceContaining("dbms.security.oidc.a:b.issuer");
        assertThatThrownBy(() -> {
                    try (var ignored = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-a:b"))
                            .withConfig(DozerDbSettings.authorization_providers, List.of("native", "oidc-a:b"))
                            .build()) {}
                })
                .hasStackTraceContaining("Unknown authentication provider oidc-a:b");
    }

    @Test
    void idTokenDisplayIsIndependentOfAccessTokenDatabaseAuthentication() {
        var config = Config.newBuilder()
                .setRaw(Map.of(
                        "dbms.security.oidc.fixture.config",
                        "token_type_authentication=access_token;token_type_principal=id_token"))
                .build();
        assertEquals("id_token", config.get(new OidcSettings("fixture").config).get("token_type_principal"));
    }

    @Test
    void idTokenCredentialModeHasAccessTokenMigrationGuidance() {
        assertThatThrownBy(() -> Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.fixture.config", "token_type_authentication=id_token"))
                        .build())
                .hasStackTraceContaining("token_type_authentication")
                .hasStackTraceContaining("access_token");
    }

    @Test
    void implicitBrowserFlowIsRefusedWithPkceMigrationGuidance() {
        assertThatThrownBy(() -> Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.fixture.auth_flow", "implicit"))
                        .build())
                .hasStackTraceContaining("dbms.security.oidc.fixture.auth_flow")
                .hasStackTraceContaining("implicit flow is unsupported")
                .hasStackTraceContaining("Authorization Code with S256 PKCE");
        var config = Config.newBuilder()
                .setRaw(Map.of("dbms.security.oidc.fixture.auth_flow", "PKCE"))
                .build();
        assertEquals("pkce", config.get(new OidcSettings("fixture").auth_flow));
    }

    @Test
    void onlyTheS256CodeChallengeMethodIsAccepted() {
        assertThatThrownBy(() -> Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.fixture.config", "code_challenge_method=plain"))
                        .build())
                .hasStackTraceContaining("code_challenge_method")
                .hasStackTraceContaining("S256");
        var config = Config.newBuilder()
                .setRaw(Map.of("dbms.security.oidc.fixture.config", "code_challenge_method=S256"))
                .build();
        assertEquals("S256", config.get(new OidcSettings("fixture").config).get("code_challenge_method"));
    }

    @Test
    void aConfidentialClientSecretIsNeverAcceptedForBrowserDelivery() {
        for (var raw : List.of(
                Map.of("dbms.security.oidc.fixture.token_params", "client_secret=browser-secret-canary-123"),
                Map.of("dbms.security.oidc.fixture.auth_params", "client_secret=browser-secret-canary-123"),
                Map.of(
                        "dbms.security.oidc.fixture.params",
                        "client_id=dozer-browser;response_type=code;scope=openid;client_secret=browser-secret-canary-123"),
                Map.of("dbms.security.oidc.fixture.token_params", "client_assertion=browser-secret-canary-123")))
            assertThatThrownBy(() -> Config.newBuilder().setRaw(raw).build())
                    .hasStackTraceContaining("public client")
                    .satisfies(failure -> assertThat(stackTrace(failure)).doesNotContain("browser-secret-canary-123"));
    }

    @Test
    void parametersThatWouldChangeTheAuthorizationCodeFlowAreRefused() {
        for (var entry : List.of(
                "params=client_id=dozer-browser;response_type=token;scope=openid",
                "auth_params=response_type=id_token",
                "params=client_id=dozer-browser;code_challenge_method=plain",
                "auth_params=code_challenge_method=plain")) {
            var split = entry.indexOf('=');
            assertThatThrownBy(() -> Config.newBuilder()
                            .setRaw(Map.of(
                                    "dbms.security.oidc.fixture." + entry.substring(0, split),
                                    entry.substring(split + 1)))
                            .build())
                    .as(entry)
                    .hasStackTraceContaining("dbms.security.oidc.fixture." + entry.substring(0, split))
                    .satisfies(failure ->
                            assertThat(stackTrace(failure)).containsAnyOf("response_type must be code", "S256"));
        }
    }

    @Test
    void parametersBrowserSetsItselfStillStartTheServer() {
        // Browser always chose these itself; a configured value is ignored (with a startup warning), as before.
        var config = Config.newBuilder()
                .setRaw(Map.of(
                        "dbms.security.oidc.fixture.params",
                        "client_id=dozer-browser;response_type=code;scope=openid profile;redirect_uri=https://elsewhere.example/",
                        "dbms.security.oidc.fixture.auth_params",
                        "prompt=login;state=fixed;nonce=fixed;response_mode=query;code_challenge_method=S256",
                        "dbms.security.oidc.fixture.token_params",
                        "code_verifier=fixed;grant_type=password",
                        "dbms.security.oidc.fixture.display_name",
                        "Fixture SSO",
                        "dbms.security.oidc.fixture.auth_endpoint",
                        "https://identity.example/auth",
                        "dbms.security.oidc.fixture.token_endpoint",
                        "https://identity.example/token"))
                .build();
        var settings = new OidcSettings("fixture");
        assertEquals("dozer-browser", config.get(settings.params).get("client_id"));
        assertEquals("login", config.get(settings.auth_params).get("prompt"));
        assertEquals("Fixture SSO", config.get(settings.display_name));
    }

    @Test
    void browserEndpointsMustBeHttpsExceptOnThisMachine() {
        for (var setting : List.of("auth_endpoint", "token_endpoint")) {
            for (var refused : List.of("http://identity.example/x", "ftp://identity.example/x", "http://10.0.0.1/x"))
                assertThatThrownBy(() -> Config.newBuilder()
                                .setRaw(Map.of("dbms.security.oidc.fixture." + setting, refused))
                                .build())
                        .as(refused)
                        .hasStackTraceContaining("dbms.security.oidc.fixture." + setting)
                        .hasStackTraceContaining("https");
            for (var accepted : List.of(
                    "https://identity.example/x",
                    "http://localhost:8080/x",
                    "http://127.0.0.1:8080/x",
                    "http://[::1]:8080/x")) {
                var config = Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.fixture." + setting, accepted))
                        .build();
                var settings = new OidcSettings("fixture");
                assertEquals(
                        accepted,
                        config.get(setting.equals("auth_endpoint") ? settings.auth_endpoint : settings.token_endpoint));
            }
        }
    }

    private static String stackTrace(Throwable failure) {
        var out = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(out));
        return out.toString();
    }

    @Test
    void externalAuthenticationWithoutARoleSourceRefusesStartupUnlessLinkedLocalUsersSupplyNativeRoles() {
        var external = new OidcSettings("fixture");
        assertThatThrownBy(() -> {
                    try (var ignored = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture"))
                            .withConfig(DozerDbSettings.authorization_providers, List.of("native"))
                            .withConfig(external.issuer, "https://identity.example/realm")
                            .withConfig(external.audience, List.of("dozerdb"))
                            .withConfig(external.jwks_uri, "https://identity.example/jwks")
                            .build()) {}
                })
                .hasStackTraceContaining("oidc-fixture is not in dbms.security.authorization_providers")
                .hasStackTraceContaining("dbms.security.require_local_user");
        try (var started = DozerDbBuilders.newInProcessBuilder()
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(DozerDbSettings.require_local_user, true)
                .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture"))
                .withConfig(DozerDbSettings.authorization_providers, List.of("native"))
                .withConfig(external.issuer, "https://identity.example/realm")
                .withConfig(external.audience, List.of("dozerdb"))
                .withConfig(external.jwks_uri, "https://identity.example/jwks")
                .build()) {
            assertEquals(true, started.config().get(DozerDbSettings.require_local_user));
        }
    }

    @Test
    void userInfoSelectionWithoutAnEndpointSourceRefusesStartup() {
        var external = new OidcSettings("fixture");
        assertThatThrownBy(() -> {
                    try (var ignored = DozerDbBuilders.newInProcessBuilder()
                            .withDisabledServer()
                            .withConfig(GraphDatabaseSettings.auth_enabled, true)
                            .withConfig(DozerDbSettings.authentication_providers, List.of("native", "oidc-fixture"))
                            .withConfig(DozerDbSettings.authorization_providers, List.of("native", "oidc-fixture"))
                            .withConfig(external.issuer, "https://identity.example/realm")
                            .withConfig(external.audience, List.of("dozerdb"))
                            .withConfig(external.jwks_uri, "https://identity.example/jwks")
                            .withConfig(external.get_groups_from_user_info, true)
                            .build()) {}
                })
                .hasStackTraceContaining("user_info_uri or well_known_discovery_uri");
    }

    @Test
    void tutorialAudienceSpellingIsRefusedWithTheReferenceSettingName() {
        assertThatThrownBy(() -> Config.newBuilder()
                        .setRaw(Map.of("dbms.security.oidc.fixture.claims.audience", "dozerdb"))
                        .build())
                .hasStackTraceContaining("dbms.security.oidc.fixture.claims.audience")
                .hasStackTraceContaining("dbms.security.oidc.fixture.audience");
    }

    @Test
    void standaloneClientIdIsAcceptedAsDocumentedUnusedAndKeptApartFromAudienceAndDisplay() {
        var config = Config.newBuilder()
                .setRaw(Map.of(
                        "dbms.security.oidc.fixture.client_id", "dozer-browser",
                        "dbms.security.oidc.fixture.audience", "dozerdb",
                        "dbms.security.oidc.fixture.config", "token_type_principal=id_token"))
                .build();
        var settings = new OidcSettings("fixture");
        assertEquals("dozer-browser", config.get(settings.client_id));
        assertEquals(List.of("dozerdb"), config.get(settings.audience));
        assertEquals("id_token", config.get(settings.config).get("token_type_principal"));
    }
}
