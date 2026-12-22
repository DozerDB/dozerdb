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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import inet.ipaddr.IPAddressString;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.configuration.GraphDatabaseInternalSettings;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Transaction;
import org.neo4j.graphdb.security.URLAccessChecker;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.DozerDbPorts;
import org.neo4j.harness.Neo4j;
import org.neo4j.kernel.impl.coreapi.InternalTransaction;
import org.neo4j.procedure.Context;
import org.neo4j.procedure.Mode;
import org.neo4j.procedure.Name;
import org.neo4j.procedure.Procedure;

/**
 * One limited native user through every enabled client route: direct Bolt, the routing connector, the transactional
 * HTTP endpoint and the Query API. The same user's file and web imports (LOAD CSV and the procedure URL checker) are
 * authorized by the LOAD privilege, separately from graph writes, inside the import root and the address boundary.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ImportAndRouteAuthorizationIntegrationTest {
    private static final String ADMIN_PASSWORD = "admin-password-123";
    private static final String PASSWORD = "limited-password-123";
    private static final ObjectMapper JSON = new ObjectMapper();

    private Neo4j server;
    private Driver admin;
    private HttpServer web;
    private final AtomicInteger webRequests = new AtomicInteger();
    private Path outside;

    public static final class Visible {
        public long visible;
        public String executing;

        public Visible(long visible, String executing) {
            this.visible = visible;
            this.executing = executing;
        }
    }

    public static final class Checked {
        public String url;

        public Checked(String url) {
            this.url = url;
        }
    }

    /** Procedures a plugin could ship: a lazy result, an inner convenience transaction and the URL checker. */
    public static final class Probe {
        @Context
        public Transaction tx;

        @Context
        public GraphDatabaseService database;

        @Context
        public URLAccessChecker urls;

        @Procedure(name = "probe.lazy", mode = Mode.READ)
        public Stream<Visible> lazy() {
            return Stream.of(1, 2).map(ignored -> {
                try (var nodes = tx.getAllNodes()) {
                    return new Visible(
                            nodes.stream().count(),
                            ((InternalTransaction) tx)
                                    .securityContext()
                                    .subject()
                                    .executingUser());
                }
            });
        }

        @Procedure(name = "probe.innerWrite", mode = Mode.WRITE)
        public void innerWrite() {
            database.executeTransactionally("CREATE (:Inner)");
        }

        @Procedure(name = "probe.checkUrl", mode = Mode.READ)
        public Stream<Checked> checkUrl(@Name("url") String url) throws Exception {
            return Stream.of(new Checked(urls.checkURL(new URL(url)).toString()));
        }
    }

    /** What one client route returned: rows of the first column, or the error code and message. */
    record Outcome(List<Object> values, String code, String message) {
        static Outcome rows(List<Object> values) {
            return new Outcome(values, null, null);
        }

        static Outcome error(String code, String message) {
            return new Outcome(null, code, message);
        }

        Outcome assertCode(String expected) {
            assertEquals(expected, code, String.valueOf(message));
            return this;
        }

        Outcome assertMessage(String fragment) {
            assertTrue(message != null && message.contains(fragment), String.valueOf(message));
            return this;
        }
    }

    @BeforeAll
    void start(@TempDir Path directory) throws IOException {
        var imports = Files.createDirectories(directory.resolve("import"));
        Files.writeString(imports.resolve("rows.csv"), "1\n2\n");
        outside = Files.writeString(directory.resolve("outside.csv"), "outside-marker\n");
        web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = web.getAddress().getPort();
        web.createContext("/", exchange -> {
            webRequests.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String location =
                    switch (path) {
                        case "/hop" -> "http://127.0.0.1:" + port + "/data.csv";
                        case "/escape" -> "http://[::1]:" + port + "/data.csv";
                        case "/tofile" -> outside.toUri().toString();
                        default -> null;
                    };
            if (location != null) {
                exchange.getResponseHeaders().add("Location", location);
                exchange.sendResponseHeaders(302, -1);
            } else {
                byte[] body = "a\nb\n".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        web.start();
        server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.load_csv_file_url_root, imports)
                .withConfig(GraphDatabaseInternalSettings.cypher_ip_blocklist, List.of(new IPAddressString("::1/128")))
                .withProcedure(Probe.class)
                .build();
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", ADMIN_PASSWORD))
                    .consume();
        }
        admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", ADMIN_PASSWORD));
        try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
            graph.run("CREATE (:Public {value: 1}), (:Secret {value: 2})").consume();
        }
        for (var statement : List.of(
                "CREATE USER limited SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                "CREATE ROLE limited_role",
                "GRANT MATCH {*} ON GRAPH neo4j NODES Public TO limited_role",
                "GRANT ROLE limited_role TO limited",
                "CREATE USER importer SET PASSWORD '" + PASSWORD + "' CHANGE NOT REQUIRED",
                "CREATE ROLE no_load",
                "DENY LOAD ON ALL DATA TO no_load",
                "GRANT ROLES editor, no_load TO importer")) {
            system(statement);
        }
    }

    @AfterAll
    void stop() {
        if (admin != null) {
            admin.close();
        }
        if (server != null) {
            server.close();
        }
        if (web != null) {
            web.stop(0);
        }
    }

    private void system(String statement) {
        try (var system = admin.session(SessionConfig.forDatabase("system"))) {
            system.run(statement).consume();
        }
    }

    private long adminCount(String pattern) {
        try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
            return graph.run("MATCH " + pattern + " RETURN count(*) AS count")
                    .single()
                    .get("count")
                    .asLong();
        }
    }

    private int routingPort() {
        return DozerDbPorts.routingPort(server);
    }

    private Outcome run(String route, String user, String database, String statement) throws Exception {
        return switch (route) {
            case "bolt" -> bolt(server.boltURI(), user, database, statement);
            case "routing-connector" ->
                bolt(URI.create("bolt://localhost:" + routingPort()), user, database, statement);
            case "http-transactional" -> http(true, user, database, statement);
            case "query-api" -> http(false, user, database, statement);
            default -> throw new IllegalArgumentException(route);
        };
    }

    private static String password(String user) {
        return user.equals("neo4j") ? ADMIN_PASSWORD : PASSWORD;
    }

    private static Outcome bolt(URI uri, String user, String database, String statement) {
        try (var driver = GraphDatabase.driver(uri, AuthTokens.basic(user, password(user)));
                var session = driver.session(SessionConfig.forDatabase(database))) {
            var values = new ArrayList<Object>();
            session.run(statement).forEachRemaining(row -> values.add(row.get(0).asObject()));
            return Outcome.rows(values);
        } catch (Neo4jException failure) {
            return Outcome.error(failure.code(), failure.getMessage());
        }
    }

    private Outcome http(boolean transactional, String user, String database, String statement) throws Exception {
        return http(server.httpURI(), transactional, user, database, statement);
    }

    /** One HTTP API request, with Basic credentials for {@code user}, or none when {@code user} is null. */
    private static Outcome http(URI base, boolean transactional, String user, String database, String statement)
            throws Exception {
        var path = transactional ? "db/" + database + "/tx/commit" : "db/" + database + "/query/v2";
        var body = transactional
                ? Map.of("statements", List.of(Map.of("statement", statement)))
                : Map.of("statement", statement);
        var request = HttpRequest.newBuilder(base.resolve(path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (user != null) {
            request.header(
                    "Authorization",
                    "Basic "
                            + Base64.getEncoder()
                                    .encodeToString((user + ":" + password(user)).getBytes(StandardCharsets.UTF_8)));
        }
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json = JSON.readTree(response.body());
            var errors = json.path("errors");
            if (errors.isArray() && !errors.isEmpty()) {
                return Outcome.error(
                        errors.get(0).path("code").asText(),
                        errors.get(0).path("message").asText());
            }
            assertTrue(response.statusCode() < 300, response.statusCode() + " " + response.body());
            var values = new ArrayList<Object>();
            var rows = transactional
                    ? json.path("results").get(0).path("data")
                    : json.path("data").path("values");
            for (var row : rows) {
                var first = transactional ? row.path("row").get(0) : row.get(0);
                values.add(JSON.treeToValue(first, Object.class));
            }
            return Outcome.rows(values);
        }
    }

    private static List<Object> longs(Outcome outcome) {
        assertEquals(null, outcome.code(), String.valueOf(outcome.message()));
        return outcome.values().stream()
                .map(value -> value instanceof Number number ? (Object) number.longValue() : value)
                .toList();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"bolt", "http-transactional", "query-api"})
    void aLimitedUserHasTheSameRightsThroughEveryEnabledRoute(String route) throws Exception {
        assertEquals(List.of(1L), longs(run(route, "limited", "neo4j", "MATCH (n) RETURN count(n)")));
        run(route, "limited", "neo4j", "CREATE (:Forbidden)").assertCode("Neo.ClientError.Security.Forbidden");
        run(route, "limited", "system", "CREATE ROLE route_forbidden").assertCode("Neo.ClientError.Security.Forbidden");
        run(route, "limited", "system", "SHOW USERS").assertCode("Neo.ClientError.Security.Forbidden");
        // A lazily produced procedure result is read with the caller's limits on every row.
        var lazy = run(route, "limited", "neo4j", "CALL probe.lazy() YIELD visible, executing RETURN visible");
        assertEquals(List.of(1L, 1L), longs(lazy));
        assertEquals(
                List.of("limited", "limited"),
                run(route, "limited", "neo4j", "CALL probe.lazy() YIELD executing RETURN executing")
                        .values());
        // A procedure that opens its own transaction still writes as the caller, who may not write.
        run(route, "limited", "neo4j", "CALL probe.innerWrite()").assertCode("Neo.ClientError.Security.Forbidden");
        // Reading a file is the LOAD privilege (PUBLIC by default); writing what was read is still a graph write.
        assertEquals(
                List.of(2L),
                longs(run(route, "limited", "neo4j", "LOAD CSV FROM 'file:///rows.csv' AS r RETURN count(r)")));
        run(route, "limited", "neo4j", "LOAD CSV FROM 'file:///rows.csv' AS r CREATE (:Imported)")
                .assertCode("Neo.ClientError.Security.Forbidden");
        assertEquals(2, adminCount("(n)"));
        try (var system = admin.session(SessionConfig.forDatabase("system"))) {
            assertEquals(
                    0,
                    system.run("SHOW ROLES YIELD role WHERE role = 'route_forbidden' RETURN role")
                            .list()
                            .size());
        }
    }

    /**
     * The separate server-side routing listener (`dbms.routing.enabled`, on by default) has no client authentication
     * in this standalone server; every attempt is refused explicitly instead of failing inside the server.
     */
    @Test
    void theRoutingConnectorRefusesEveryClientExplicitly() throws Exception {
        for (var user : List.of("limited", "neo4j")) {
            run("routing-connector", user, "neo4j", "RETURN 1")
                    .assertCode("Neo.ClientError.Security.Unauthorized")
                    .assertMessage("routing connector");
        }
    }

    /** With authentication disabled both HTTP API endpoints answer a request that carries no credentials. */
    @Test
    void withAuthenticationDisabledTheHttpApiAnswersWithoutCredentials(@TempDir Path home) throws Exception {
        try (var open = DozerDbBuilders.newInProcessBuilder(home)
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .build()) {
            for (var transactional : List.of(true, false)) {
                assertEquals(
                        List.of(1L),
                        longs(http(open.httpURI(), transactional, null, "neo4j", "RETURN 1")),
                        transactional ? "transactional endpoint" : "Query API");
            }
        }
    }

    /**
     * With authentication disabled every route is open, and so is the routing listener: it answers every client exactly
     * as the Bolt connector does, with full graph access. Role administration is refused on both, naming the
     * authentication setting, because an installation created without authentication has no native policy. This
     * characterizes the behaviour; it is not a supported deployment.
     */
    @Test
    void withAuthenticationDisabledTheRoutingListenerAnswersLikeTheBoltConnector(@TempDir Path home) {
        try (var open = DozerDbBuilders.newInProcessBuilder(home)
                .withDisabledServer()
                .withConfig(GraphDatabaseSettings.auth_enabled, false)
                .build()) {
            for (var uri : List.of(open.boltURI(), URI.create("bolt://localhost:" + DozerDbPorts.routingPort(open)))) {
                var label = uri.equals(open.boltURI()) ? "bolt" : "routing listener";
                try (var driver = GraphDatabase.driver(uri, AuthTokens.none());
                        var graph = driver.session(SessionConfig.forDatabase("neo4j"));
                        var system = driver.session(SessionConfig.forDatabase("system"))) {
                    graph.run("CREATE (:WithoutAuthentication)").consume();
                    assertEquals(
                            List.of("neo4j", "system"),
                            system.run("SHOW DATABASES YIELD name RETURN name ORDER BY name").list().stream()
                                    .map(row -> row.get("name").asString())
                                    .toList(),
                            label);
                    var administration = assertThrows(
                            Neo4jException.class,
                            () -> system.run("CREATE ROLE without_authentication")
                                    .consume());
                    assertEquals("Neo.ClientError.Statement.ArgumentError", administration.code(), label);
                    assertTrue(
                            administration.getMessage().contains("dbms.security.auth_enabled"),
                            administration.getMessage());
                }
            }
            try (var driver = GraphDatabase.driver(open.boltURI(), AuthTokens.none());
                    var graph = driver.session(SessionConfig.forDatabase("neo4j"))) {
                assertEquals(
                        2,
                        graph.run("MATCH (n:WithoutAuthentication) RETURN count(n) AS count")
                                .single()
                                .get("count")
                                .asLong());
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"bolt", "http-transactional", "query-api"})
    void loadIsAuthorizedIndependentlyFromGraphWrites(String route) throws Exception {
        String web = "http://127.0.0.1:" + this.web.getAddress().getPort() + "/data.csv";
        int before = webRequests.get();
        try {
            // The editor writes, but a LOAD deny refuses every source before anything is opened or fetched.
            assertEquals(List.of(), longs(run(route, "importer", "neo4j", "CREATE (:Public {value: 99})")));
            run(route, "importer", "neo4j", "LOAD CSV FROM 'file:///rows.csv' AS r RETURN count(r)")
                    .assertCode("Neo.ClientError.Security.Forbidden")
                    .assertMessage("is denied");
            run(route, "importer", "neo4j", "LOAD CSV FROM '" + web + "' AS r RETURN count(r)")
                    .assertCode("Neo.ClientError.Security.Forbidden")
                    .assertMessage("is denied");
            run(route, "importer", "neo4j", "CALL probe.checkUrl('" + web + "')")
                    .assertMessage("LOAD on URL '" + web + "' is denied");
            assertEquals(before, webRequests.get());
            // Removing only the deny restores import without any other change.
            system("REVOKE DENY LOAD ON ALL DATA FROM no_load");
            assertEquals(
                    List.of(2L),
                    longs(run(route, "importer", "neo4j", "LOAD CSV FROM 'file:///rows.csv' AS r RETURN count(r)")));
            assertEquals(
                    List.of(2L),
                    longs(run(route, "importer", "neo4j", "LOAD CSV FROM '" + web + "' AS r RETURN count(r)")));
            assertEquals(
                    List.of(web),
                    run(route, "importer", "neo4j", "CALL probe.checkUrl('" + web + "')")
                            .values());
        } finally {
            system("DENY LOAD ON ALL DATA TO no_load");
            try (var graph = admin.session(SessionConfig.forDatabase("neo4j"))) {
                graph.run("MATCH (n:Public {value: 99}) DELETE n").consume();
            }
        }
    }

    @Test
    void webImportChecksEveryRedirectHopAgainstTheAddressBoundary() throws Exception {
        int port = web.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;
        assertEquals(
                List.of(2L),
                longs(run("bolt", "limited", "neo4j", "LOAD CSV FROM '" + base + "/hop' AS r RETURN count(r)")));
        for (String blocked : List.of(base + "/escape", "http://[::1]:" + port + "/data.csv")) {
            run("bolt", "limited", "neo4j", "LOAD CSV FROM '" + blocked + "' AS r RETURN count(r)")
                    .assertMessage("blocked via the configuration property internal.dbms.cypher_ip_blocklist");
        }
        run("bolt", "limited", "neo4j", "CALL probe.checkUrl('http://[::1]:" + port + "/data.csv')")
                .assertMessage("blocked via the configuration property internal.dbms.cypher_ip_blocklist");
        // A redirect that changes the scheme is not followed into the file system.
        var toFile = run("bolt", "limited", "neo4j", "LOAD CSV FROM '" + base + "/tofile' AS r RETURN r");
        assertTrue(toFile.code() != null, String.valueOf(toFile.values()));
        assertFalse(String.valueOf(toFile.message()).contains("outside-marker"), toFile.message());
    }

    @Test
    void fileImportStaysInsideTheImportRoot() throws Exception {
        for (String escape : List.of(
                "file:///../outside.csv", "file:///%2e%2e/outside.csv", "file:///" + outside.toAbsolutePath())) {
            var outcome = run("bolt", "limited", "neo4j", "LOAD CSV FROM '" + escape + "' AS r RETURN r[0]");
            assertTrue(outcome.code() != null, escape + " returned " + outcome.values());
            assertFalse(String.valueOf(outcome.message()).contains("outside-marker"), outcome.message());
        }
        run("bolt", "limited", "neo4j", "LOAD CSV FROM 'file://remote/rows.csv' AS r RETURN r")
                .assertMessage("file URL may not contain an authority section");
        // The procedure URL checker authorizes LOAD only; confining a file path is the calling plugin's job.
        assertEquals(
                List.of("file:/../outside.csv"),
                run("bolt", "limited", "neo4j", "CALL probe.checkUrl('file:/../outside.csv')")
                        .values());
    }

    @Test
    void fileUrlsCanBeDisabledWhileWebImportRemains(@TempDir Path home) throws Exception {
        try (var disabled = DozerDbBuilders.newInProcessBuilder(home)
                        .withDisabledServer()
                        .withConfig(GraphDatabaseSettings.auth_enabled, false)
                        .withConfig(GraphDatabaseSettings.allow_file_urls, false)
                        .build();
                var driver = GraphDatabase.driver(disabled.boltURI(), AuthTokens.none());
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var refusal = assertThrows(
                    Neo4jException.class,
                    () -> session.run("LOAD CSV FROM 'file:///rows.csv' AS r RETURN r")
                            .consume());
            assertTrue(
                    refusal.getMessage().contains("dbms.security.allow_csv_import_from_file_urls"),
                    refusal.getMessage());
            assertEquals(
                    2,
                    session.run("LOAD CSV FROM 'http://127.0.0.1:"
                                    + web.getAddress().getPort() + "/data.csv' AS r RETURN count(r) AS rows")
                            .single()
                            .get("rows")
                            .asLong());
        }
    }
}
