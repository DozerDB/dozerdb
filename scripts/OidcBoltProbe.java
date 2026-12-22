/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Map;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;

/** Independent host Java driver lane; this process acquires its own Keycloak token over trusted HTTPS. */
class OidcBoltProbe {
    /** The driver on the class path, as its own JAR manifest names it. */
    private static final String JAVA_DRIVER = GraphDatabase.class.getPackage().getImplementationVersion();
    /**
     * The limit of one request or connect: half the run's wait limit, 60 s by default, as request() of
     * scripts/wait_limit.py. scripts/oidc-java-check.py has checked the variable before it starts this probe.
     */
    private static final Duration REQUEST = Duration.ofMillis(Math.round(
            Double.parseDouble(System.getenv().getOrDefault("DOZERDB_WAIT_LIMIT_SECONDS", "120")) * 500));

    public static void main(String[] args) {
        try { probe(Path.of(args[0])); }
        catch (Throwable failure) {
            // Never print provider responses, credentials, authentication maps or exception messages.
            int line = -1;
            for (var frame : failure.getStackTrace())
                if (frame.getClassName().equals("OidcBoltProbe")) { line = frame.getLineNumber(); break; }
            System.err.println("RESULT FAIL (independent Java OIDC admission; line " + line + "; "
                    + failure.getClass().getSimpleName() + ")");
            System.exit(1);
        }
    }

    private static void probe(Path state) throws Exception {
        if (!"Temurin-21.0.13.1+2".equals(System.getProperty("java.vendor.version")))
            throw new IllegalStateException("Pinned JDK required");
        var mapper = new ObjectMapper();
        var cfg = mapper.readTree(Files.readAllBytes(state.resolve("private.json")));
        var ca = state.resolve("tls/root.crt");
        var roots = KeyStore.getInstance(KeyStore.getDefaultType()); roots.load(null, null);
        try (var input = Files.newInputStream(ca)) {
            int i = 0;
            for (var certificate : CertificateFactory.getInstance("X.509").generateCertificates(input))
                roots.setCertificateEntry("ca-" + i++, certificate);
        }
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); trust.init(roots);
        var tls = SSLContext.getInstance("TLS"); tls.init(null, trust.getTrustManagers(), null);
        try (var http = HttpClient.newBuilder().sslContext(tls).connectTimeout(REQUEST)
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            var issuer = cfg.path("idpOrigin").asText() + "/realms/dozer-fixture";
            String service = cfg.path("secrets").path("service").asText();
            String token = issue(http, mapper, issuer, "dozer-service", service, null).path("access_token").asText();
            var options = Config.builder().withEncryption()
                    .withTrustStrategy(Config.TrustStrategy.trustCustomCertificateSignedBy(ca.toFile()))
                    .withConnectionTimeout(REQUEST.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    .withMaxTransactionRetryTime(0, java.util.concurrent.TimeUnit.SECONDS).build();
            var uri = URI.create("bolt://" + cfg.path("dbHost").asText() + ":" + cfg.path("boltPort").asInt());
            try (var driver = GraphDatabase.driver(uri, AuthTokens.custom("", token, "oidc-fixture", "bearer", Map.of()), options);
                    var graph = driver.session(SessionConfig.forDatabase("neo4j"));
                    var system = driver.session(SessionConfig.forDatabase("system"))) {
                var read = graph.run("MATCH (n:FixtureProbe) RETURN n.value AS value");
                require(read.single().get("value").asInt() == 41);
                var protocol = read.consume().server().protocolVersion();
                require(protocol.matches("[0-9]+\\.[0-9]+"));
                System.out.println("PASS independent Java negotiated Bolt " + protocol
                        + "; session authentication supported=" + driver.supportsSessionAuth());
                forbidden(() -> graph.run("MATCH (n:FixtureProbe) SET n.value = 999").consume());
                forbidden(() -> system.run("CREATE ROLE java_oidc_escalated").consume());
                forbidden(() -> system.run("SHOW USERS").consume());
                System.out.println("PASS independent Java Keycloak service token read and database-denied write/admin");
            }
            try (var admin = GraphDatabase.driver(uri, AuthTokens.basic("neo4j", cfg.path("native").path("admin").asText()), options);
                    var graph = admin.session(SessionConfig.forDatabase("neo4j"));
                    var system = admin.session(SessionConfig.forDatabase("system"))) {
                require(graph.run("MATCH (n:FixtureProbe) RETURN n.value AS value").single().get("value").asInt() == 41);
                require(system.run("SHOW ROLES YIELD role WHERE role = 'java_oidc_escalated' RETURN role").list().isEmpty());
            }
            String wrongAudience = issue(http, mapper, issuer, "fixture-operator",
                    cfg.path("secrets").path("operator").asText(), null).path("access_token").asText();
            refused(uri, options, AuthTokens.bearer(wrongAudience), null);
            refused(uri, options, AuthTokens.custom("", wrongAudience, "oidc-fixture", "bearer", Map.of()), null);
            System.out.println("PASS independent Java native controls unchanged and wrong-resource Keycloak token rejected");
            // Explicit dispatch: an unknown provider or the native realm never receives the bearer.
            refused(uri, options, AuthTokens.custom("", token, "oidc-unknown", "bearer", Map.of()), null);
            refused(uri, options, AuthTokens.custom("", token, "native", "bearer", Map.of()), null);
            System.out.println("PASS independent Java explicit provider dispatch without native fallback");
            // The Basic migration envelope: the access token as credentials under the provider realm; the
            // principal is ignored and the token alone decides the identity and its mapped role.
            try (var driver = GraphDatabase.driver(uri, AuthTokens.basic("neo4j", token, "oidc-fixture"), options);
                    var graph = driver.session(SessionConfig.forDatabase("neo4j"));
                    var system = driver.session(SessionConfig.forDatabase("system"))) {
                require(graph.run("MATCH (n:FixtureProbe) RETURN n.value AS value").single().get("value").asInt() == 41);
                forbidden(() -> graph.run("MATCH (n:FixtureProbe) SET n.value = 999").consume());
                forbidden(() -> system.run("CREATE ROLE java_oidc_escalated").consume());
            }
            // Beside native, realm-less Basic is a native password and the token is never tried as a token.
            refused(uri, options, AuthTokens.basic("neo4j", token), null);
            System.out.println("PASS independent Java Basic envelope reaches only the named provider; realm-less Basic stays native");
            // This process asks Keycloak for its own OpenID response; the ID token is a different credential.
            JsonNode openid = issue(http, mapper, issuer, "dozer-service", service, "openid");
            JsonNode id = openid.get("id_token");
            require(id != null && id.isTextual() && id.textValue().length() <= 16384 && !id.textValue().equals(token));
            var purpose = mapper.readTree(java.util.Base64.getUrlDecoder().decode(id.textValue().split("\\.")[1]));
            require("ID".equals(purpose.path("typ").asText()));
            String guidance = "ID-token credential mode is unsupported";
            refused(uri, options, AuthTokens.bearer(id.textValue()), guidance);
            refused(uri, options, AuthTokens.custom("", id.textValue(), "oidc-fixture", "bearer", Map.of()), guidance);
            System.out.println("PASS independent Java real Keycloak ID token rejected with migration guidance");
            System.out.println("RESULT PASS (Java driver " + JAVA_DRIVER + "; JDK " + System.getProperty("java.version") + ")");
        }
    }

    private static void refused(URI uri, Config options, org.neo4j.driver.AuthToken auth, String guidance) {
        try (var denied = GraphDatabase.driver(uri, auth, options)) {
            denied.verifyConnectivity();
        } catch (Neo4jException expected) {
            // The refusal text is compared, never printed.
            require(expected.code() != null && expected.code().startsWith("Neo.ClientError.Security."));
            require(guidance == null || (expected.getMessage() != null && expected.getMessage().contains(guidance)));
            return;
        }
        throw new AssertionError("Refused credential was admitted");
    }

    private static JsonNode issue(HttpClient http, ObjectMapper mapper, String issuer, String client, String secret, String scope) throws Exception {
        var form = "grant_type=client_credentials&client_id=" + URLEncoder.encode(client, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(secret, StandardCharsets.UTF_8)
                + (scope == null ? "" : "&scope=" + URLEncoder.encode(scope, StandardCharsets.UTF_8));
        var response = http.send(HttpRequest.newBuilder(URI.create(issuer + "/protocol/openid-connect/token"))
                .timeout(REQUEST).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        require(response.statusCode() == 200 && response.body().length() <= 65536);
        JsonNode tokens = mapper.readTree(response.body());
        JsonNode token = tokens.get("access_token");
        require(token != null && token.isTextual() && token.textValue().length() <= 16384);
        return tokens;
    }
    private static void forbidden(Runnable operation) {
        try { operation.run(); } catch (Neo4jException denied) {
            require("Neo.ClientError.Security.Forbidden".equals(denied.code())); return;
        }
        throw new AssertionError("Forbidden operation succeeded");
    }
    private static void require(boolean condition) { if (!condition) throw new AssertionError("Independent client assertion failed"); }
}
