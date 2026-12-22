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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.DozerDbSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.harness.DozerDbBuilders;

/** What Browser reads from the server's discovery endpoints, over real HTTP on the HTTP and Bolt ports. */
class OidcDiscoveryIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void browserProvidersAreAdvertisedOnTheHttpAndBoltDiscoveryEndpoints(@TempDir Path home) throws Exception {
        var browser = new OidcSettings("fixture");
        var service = new OidcSettings("service");
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                        .withConfig(
                                DozerDbSettings.authentication_providers,
                                List.of("native", "oidc-fixture", "oidc-service"))
                        .withConfig(
                                DozerDbSettings.authorization_providers,
                                List.of("native", "oidc-fixture", "oidc-service"))
                        .withConfig(browser.jwks_uri, provider.issuer() + "/jwks")
                        .withConfig(browser.display_name, "Fixture \"SSO\"")
                        .withConfig(browser.auth_flow, "pkce")
                        .withConfig(browser.auth_endpoint, provider.issuer() + "/auth")
                        .withConfig(browser.token_endpoint, provider.issuer() + "/token")
                        .withConfig(browser.well_known_discovery_uri, provider.issuer() + "/discovery-good")
                        .withConfig(
                                browser.params,
                                java.util.Map.of(
                                        "client_id",
                                        "dozer-browser",
                                        "response_type",
                                        "code",
                                        "scope",
                                        "openid profile"))
                        .withConfig(browser.auth_params, java.util.Map.of("prompt", "login"))
                        .withConfig(
                                browser.config,
                                java.util.Map.of("token_type_principal", "id_token", "principal", "preferred_username"))
                        // A provider for direct service clients only: no Browser client, so not advertised.
                        .withConfig(service.issuer, provider.issuer())
                        .withConfig(service.audience, List.of("dozerdb"))
                        .withConfig(service.ca_bundle, provider.ca)
                        .withConfig(service.jwks_uri, provider.issuer() + "/jwks")
                        .build()) {
            // The Java 17 client is not closeable.
            var client = HttpClient.newHttpClient();
            var http = get(client, server.httpURI());
            var bolt = get(
                    client, URI.create("http://localhost:" + server.boltURI().getPort() + "/"));
            assertEquals("DozerDB", http.path("neo4j_edition").asText(), http.toString());
            for (var document : List.of(http, bolt)) {
                var providers = document.path("auth_config").path("oidc_providers");
                assertEquals(1, providers.size(), document.toString());
                var advertised = providers.get(0);
                assertEquals(
                        Set.of(
                                "id",
                                "name",
                                "auth_flow",
                                "issuer",
                                "auth_endpoint",
                                "token_endpoint",
                                "well_known_discovery_uri",
                                "params",
                                "auth_params",
                                "token_params",
                                "config",
                                "visible"),
                        names(advertised));
                assertEquals("oidc-fixture", advertised.path("id").asText());
                assertEquals("Fixture \"SSO\"", advertised.path("name").asText());
                assertEquals("pkce", advertised.path("auth_flow").asText());
                assertEquals(provider.issuer(), advertised.path("issuer").asText());
                assertEquals(
                        provider.issuer() + "/auth",
                        advertised.path("auth_endpoint").asText());
                assertEquals(
                        provider.issuer() + "/token",
                        advertised.path("token_endpoint").asText());
                assertEquals(
                        provider.issuer() + "/discovery-good",
                        advertised.path("well_known_discovery_uri").asText());
                assertEquals(
                        JSON.readTree(
                                "{\"client_id\":\"dozer-browser\",\"response_type\":\"code\",\"scope\":\"openid profile\"}"),
                        advertised.path("params"));
                assertEquals(JSON.readTree("{\"prompt\":\"login\"}"), advertised.path("auth_params"));
                assertEquals(JSON.readTree("{}"), advertised.path("token_params"));
                assertEquals(
                        JSON.readTree(
                                "{\"code_challenge_method\":\"S256\",\"token_type_authentication\":\"access_token\","
                                        + "\"token_type_principal\":\"id_token\",\"principal\":\"preferred_username\"}"),
                        advertised.path("config"));
                assertTrue(advertised.path("visible").asBoolean());
                // Server-only trust and mapping never leave the server.
                for (var hidden : List.of("dozerdb", "jwks", "provider-ca", "groups", "audience"))
                    assertFalse(advertised.toString().contains(hidden), hidden);
            }
        }
    }

    @Test
    void parametersBrowserSetsItselfAreNotAdvertisedAndAreNamedInAStartupWarning(@TempDir Path home) throws Exception {
        var browser = new OidcSettings("fixture");
        try (var provider = new OidcAdmissionIntegrationTest.Provider(home);
                var server = OidcAdmissionIntegrationTest.oidc(DozerDbBuilders.newInProcessBuilder(), provider)
                        .withConfig(browser.jwks_uri, provider.issuer() + "/jwks")
                        .withConfig(browser.auth_endpoint, provider.issuer() + "/auth")
                        .withConfig(browser.token_endpoint, provider.issuer() + "/token")
                        .withConfig(
                                browser.params,
                                java.util.Map.of(
                                        "client_id",
                                        "dozer-browser",
                                        "redirect_uri",
                                        "https://elsewhere.example/redirect-canary"))
                        .withConfig(browser.auth_params, java.util.Map.of("prompt", "login", "state", "state-canary"))
                        .withConfig(
                                browser.token_params,
                                java.util.Map.of("audience", "dozerdb", "code_verifier", "verifier-canary"))
                        .build()) {
            // The Java 17 client is not closeable.
            var client = HttpClient.newHttpClient();
            var advertised = get(client, server.httpURI())
                    .path("auth_config")
                    .path("oidc_providers")
                    .get(0);
            assertEquals(
                    JSON.readTree("{\"client_id\":\"dozer-browser\",\"response_type\":\"code\",\"scope\":\"openid\"}"),
                    advertised.path("params"));
            assertEquals(JSON.readTree("{\"prompt\":\"login\"}"), advertised.path("auth_params"));
            assertEquals(JSON.readTree("{\"audience\":\"dozerdb\"}"), advertised.path("token_params"));
            var out = new java.io.ByteArrayOutputStream();
            server.printLogs(new java.io.PrintStream(out, true, java.nio.charset.StandardCharsets.UTF_8));
            var log = out.toString(java.nio.charset.StandardCharsets.UTF_8);
            for (var named : List.of(
                    "dbms.security.oidc.fixture.params redirect_uri",
                    "dbms.security.oidc.fixture.auth_params state",
                    "dbms.security.oidc.fixture.token_params code_verifier")) assertTrue(log.contains(named), named);
            for (var value : List.of("redirect-canary", "state-canary", "verifier-canary"))
                assertFalse(log.contains(value), value);
        }
    }

    @Test
    void aNativeOnlyServerAdvertisesNoAuthConfiguration() throws Exception {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .build()) {
            // The Java 17 client is not closeable.
            var client = HttpClient.newHttpClient();
            var http = get(client, server.httpURI());
            assertFalse(http.has("auth_config"), http.toString());
            assertTrue(http.has("bolt_direct"), http.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theHttpEndpointNamesDozerDbWhileComponentsKeepsTheValueClientsCompare(boolean authenticated) throws Exception {
        try (var server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, authenticated)
                .build()) {
            // The Java 17 client is not closeable.
            var client = HttpClient.newHttpClient();
            var http = get(client, server.httpURI());
            assertEquals("DozerDB", http.path("neo4j_edition").asText(), http.toString());
            assertFalse(http.path("neo4j_version").asText().isEmpty(), http.toString());
            try (var tx = server.defaultDatabaseService().beginTx();
                    var rows = tx.execute("CALL dbms.components() YIELD name, edition "
                            + "WITH name, edition WHERE name = 'Neo4j Kernel' RETURN edition")) {
                assertEquals("enterprise", rows.next().get("edition"));
                assertFalse(rows.hasNext());
            }
        }
    }

    private static Set<String> names(JsonNode node) {
        var names = new TreeSet<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static JsonNode get(HttpClient client, URI uri) throws Exception {
        var response = client.send(
                HttpRequest.newBuilder(uri)
                        .header("Accept", "application/json")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), uri + " " + response.body());
        return JSON.readTree(response.body());
    }
}
