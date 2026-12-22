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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.dozerdb.test.WaitLimit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.harness.DozerDbBuilders;
import org.neo4j.harness.Neo4j;

/**
 * A refused native login costs the server the same password-hashing work whatever name it used: a name that is no
 * user, a user without a native password, and a user with another password each have one password checked, with
 * the same number of digest rounds, and get the same answer and the same security log entry. The work is counted
 * ({@link PasswordChecks}), never timed. What still tells an existing name apart is unchanged and asserted here
 * too: only an existing user with a native password is locked out after repeated failures.
 */
class LoginWorkIntegrationTest {
    private static final String PASSWORD = "login-work-Password-123";
    private static final String WRONG = "login-work-Wrong-456";
    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";
    private static final String RATE_LIMIT = "Neo.ClientError.Security.AuthenticationRateLimit";

    @TempDir
    static Path home;

    private static PasswordChecks checks;
    private static SecurityLogFile log;
    private static Neo4j server;

    @BeforeAll
    static void start() throws Exception {
        checks = PasswordChecks.counted();
        log = SecurityLogFile.in(home.resolve("logs"));
        server = DozerDbBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.auth_enabled, true)
                .withConfig(GraphDatabaseSettings.server_logging_config_path, log.configuration())
                .build();
        try (var bootstrap = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", "neo4j"));
                var system = bootstrap.session(SessionConfig.forDatabase("system"))) {
            system.run("ALTER CURRENT USER SET PASSWORD FROM 'neo4j' TO $password", Map.of("password", PASSWORD))
                    .consume();
        }
        try (var admin = GraphDatabase.driver(server.boltURI(), AuthTokens.basic("neo4j", PASSWORD));
                var system = admin.session(SessionConfig.forDatabase("system"))) {
            for (String name : List.of("known", "locked"))
                system.run(
                                "CREATE USER " + name + " SET PASSWORD $password CHANGE NOT REQUIRED",
                                Map.of("password", PASSWORD))
                        .consume();
            // Local users that only an external provider can authenticate: they have no native password.
            for (String name : List.of("linked", "outsider"))
                system.run("CREATE USER " + name + " SET AUTH 'oidc-corporate' {SET ID '" + name + "-subject'}")
                        .consume();
        }
    }

    @AfterAll
    static void stop() {
        // The counting provider is the JVM's, so it is removed also when the server fails to close.
        try {
            if (server != null) server.close();
        } finally {
            if (checks != null) checks.close();
        }
    }

    @Test
    void aRefusedLoginChecksOnePasswordWhateverItsName() throws Exception {
        var accepted = checks.work();
        assertEquals("logged in", bolt("known", PASSWORD));
        var one = checks.work().since(accepted);
        assertEquals(1, one.checks(), "password checks of an accepted login");
        assertTrue(one.rounds() > 1, "the password hash is iterated: " + one);

        // The name the client sends, and what the server has under it.
        var names = List.of("known", "linked", "nobody");
        var answers = new LinkedHashMap<String, List<String>>();
        var client = HttpClient.newHttpClient();
        for (String name : names) {
            var before = checks.work();
            String overBolt = bolt(name, WRONG);
            assertEquals(one, checks.work().since(before), "the work of a login refused over Bolt for " + name);
            before = checks.work();
            String overHttp = http(client, name, WRONG);
            assertEquals(one, checks.work().since(before), "the work of a login refused over HTTP for " + name);
            answers.put(name, List.of(overBolt, overHttp));
        }
        assertTrue(answers.get("known").get(0).contains(UNAUTHORIZED), answers.toString());
        assertTrue(answers.get("known").get(1).startsWith("401 "), answers.toString());
        assertTrue(answers.get("known").get(1).contains(UNAUTHORIZED), answers.toString());
        for (String name : names) assertEquals(answers.get("known"), answers.get(name), "what " + name + " was told");

        var written = refusals(names, 2);
        var known = written.get("known");
        for (var entry : known) {
            assertEquals("AUTHENTICATION_FAILURE", entry.get("action"), log.text());
            assertEquals("INVALID_CREDENTIALS", entry.get("reason"), log.text());
            assertEquals("DENIED", entry.get("outcome"), log.text());
        }
        for (String name : names) assertEquals(known, written.get(name), "the security log entries for " + name);
    }

    @Test
    void onlyAnExistingNameIsLockedOutAfterRepeatedFailures() {
        int limit = GraphDatabaseSettings.auth_max_failed_attempts.defaultValue();
        assertTrue(limit > 0, "the default locks out");
        var first = checks.work();
        String refused = bolt("stranger", WRONG);
        var one = checks.work().since(first);
        assertTrue(refused.contains(UNAUTHORIZED), refused);
        assertEquals(1, one.checks(), "password checks of a refused login");
        // A name that is no user is refused the same way however often it fails, each time at the same cost. The
        // server keeps no count for it: it could be made to count any number of names. A user without a native
        // password is refused before the count of failed attempts is kept, so it is never locked out either.
        for (String name : List.of("stranger", "outsider"))
            for (int attempt = 0; attempt < 4 * limit; attempt++) {
                var before = checks.work();
                assertEquals(refused, bolt(name, WRONG), name + " attempt " + attempt);
                assertEquals(one, checks.work().since(before), "the work of " + name + " attempt " + attempt);
            }
        for (int attempt = 0; attempt < limit; attempt++) {
            var before = checks.work();
            assertEquals(refused, bolt("locked", WRONG), "attempt " + attempt);
            assertEquals(one, checks.work().since(before), "the work of attempt " + attempt);
        }
        String locked = bolt("locked", PASSWORD);
        assertTrue(locked.contains(RATE_LIMIT), locked);
    }

    /** What a Bolt client is told when it logs in and reads: {@code logged in}, or everything its error states. */
    private static String bolt(String name, String password) {
        try (var driver = GraphDatabase.driver(server.boltURI(), AuthTokens.basic(name, password));
                var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("RETURN 1").consume();
            return "logged in";
        } catch (Neo4jException failure) {
            return failure.getClass().getName() + " " + failure.code() + " " + failure.gqlStatus() + " "
                    + failure.statusDescription() + " " + failure.getMessage();
        }
    }

    /** What an HTTP client is told: the status, the challenge and the body. */
    private static String http(HttpClient client, String name, String password) throws Exception {
        var response = client.send(
                HttpRequest.newBuilder(server.httpURI().resolve("db/neo4j/tx/commit"))
                        .version(HttpClient.Version.HTTP_1_1)
                        .header(
                                "Authorization",
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        (name + ":" + password).getBytes(StandardCharsets.UTF_8)))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"statements\":[{\"statement\":\"RETURN 1\"}]}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + " " + response.headers().allValues("WWW-Authenticate") + " " + response.body();
    }

    /**
     * The security log entries of the refused logins of each name, in the order written, once each name has
     * {@code expected} of them, without what differs between any two logins.
     */
    private static Map<String, List<Map<String, Object>>> refusals(List<String> names, int expected) throws Exception {
        var found = new java.util.concurrent.atomic.AtomicReference<Map<String, List<Map<String, Object>>>>();
        WaitLimit.until(
                "each of " + names + " has " + expected + " refused logins in the security log",
                () -> {
                    var written = new LinkedHashMap<String, List<Map<String, Object>>>();
                    for (String name : names) written.put(name, new ArrayList<>());
                    for (var entry : log.entries())
                        if (entry.get("dozerdb") instanceof Map<?, ?> event
                                && written.containsKey(event.get("attemptedUser"))
                                && !"SUCCESS".equals(event.get("outcome"))) {
                            var comparable = new TreeMap<String, Object>();
                            event.forEach((field, value) -> comparable.put((String) field, value));
                            // The entry, the connection and the name the client sent.
                            for (String own : List.of(
                                    "eventId", "eventTime", "sequence", "source", "connectionId", "attemptedUser"))
                                assertNotNull(comparable.remove(own), own);
                            written.get((String) event.get("attemptedUser")).add(comparable);
                        }
                    found.set(written);
                    return written.values().stream().allMatch(entries -> entries.size() >= expected);
                },
                () -> "a refused login was not logged:\n" + log.textOrFailure());
        for (String name : names) assertEquals(expected, found.get().get(name).size(), log.text());
        return found.get();
    }
}
